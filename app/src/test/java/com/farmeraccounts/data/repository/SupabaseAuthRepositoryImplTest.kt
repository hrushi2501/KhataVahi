package com.farmeraccounts.data.repository

import android.content.Context
import android.util.AtomicFile
import androidx.test.core.app.ApplicationProvider
import com.farmeraccounts.core.network.EncryptedSessionManager
import com.farmeraccounts.core.network.OwnerAuthPreferences
import com.farmeraccounts.domain.repository.AuthFailure
import com.farmeraccounts.domain.repository.AuthFailureCode
import com.farmeraccounts.domain.repository.AuthState
import io.github.jan.supabase.auth.Auth
import io.github.jan.supabase.auth.MemorySessionManager
import io.github.jan.supabase.auth.auth
import io.github.jan.supabase.auth.user.UserInfo
import io.github.jan.supabase.auth.user.UserSession
import io.github.jan.supabase.createSupabaseClient
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.Executors
import javax.crypto.KeyGenerator

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SupabaseAuthRepositoryImplTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun `init transitions to SECURE_STORAGE error when EncryptedSessionManager reports storageUnavailable`() = runBlocking {
        val prefs = OwnerAuthPreferences(context)
        prefs.setEnabled(true)
        prefs.rememberIdentity("owner-1", "farmer@example.com")

        val dir = Files.createTempDirectory("auth-keystore-corrupt").toFile()
        val sessionFile = File(dir, "session.bin")
        sessionFile.writeBytes(byteArrayOf(0x01, 0x02, 0x03, 0x04)) // corrupt payload
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val manager = EncryptedSessionManager(
            AtomicFile(sessionFile),
            key = { key },
            legacy = { MemorySessionManager() },
            preferences = prefs,
            boundOwner = { null }
        )

        val client = createSupabaseClient("http://127.0.0.1:1", "anon-key") {
            install(Auth) {
                sessionManager = manager
                codeVerifierCache = io.github.jan.supabase.auth.MemoryCodeVerifierCache()
            }
        }

        val repo = SupabaseAuthRepositoryImpl(context, client)
        val deadline = System.currentTimeMillis() + 3_000L
        while (repo.authState.value !is AuthState.Error && System.currentTimeMillis() < deadline) {
            delay(20L)
        }
        val state = repo.authState.value
        assertTrue("Expected AuthState.Error, got $state", state is AuthState.Error)
        assertEquals(AuthFailure(AuthFailureCode.SECURE_STORAGE).message, (state as AuthState.Error).message)
    }

    @Test
    fun `refreshSession distinguishes terminal invalid_grant from transient 5xx`() = runBlocking {
        val prefs = OwnerAuthPreferences(context)
        prefs.setEnabled(true)
        prefs.rememberIdentity("owner-1", "farmer@example.com")

        var returnStatus = 500
        var returnBody = """{"error":"server_error"}"""

        val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val executor = Executors.newSingleThreadExecutor()
        executor.submit {
            while (!server.isClosed) {
                try {
                    val socket = server.accept()
                    socket.use { s ->
                        val reader = s.getInputStream().bufferedReader()
                        var contentLength = 0
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.startsWith("Content-Length:", ignoreCase = true)) {
                                contentLength = line.substringAfter(":").trim().toIntOrNull() ?: 0
                            }
                            if (line.isEmpty()) break
                        }
                        if (contentLength > 0) {
                            val buf = CharArray(contentLength)
                            var read = 0
                            while (read < contentLength) {
                                val count = reader.read(buf, read, contentLength - read)
                                if (count <= 0) break
                                read += count
                            }
                        }
                        val bodyBytes = returnBody.toByteArray(Charsets.UTF_8)
                        val statusText = if (returnStatus == 400) "Bad Request" else "Internal Server Error"
                        val authHeader = if (returnStatus == 401) "WWW-Authenticate: Bearer\r\n" else ""
                        val response = "HTTP/1.1 $returnStatus $statusText\r\n" +
                            authHeader +
                            "Content-Type: application/json\r\n" +
                            "Content-Length: ${bodyBytes.size}\r\n" +
                            "Connection: close\r\n\r\n"
                        s.getOutputStream().write(response.toByteArray(Charsets.US_ASCII))
                        s.getOutputStream().write(bodyBytes)
                        s.getOutputStream().flush()
                    }
                } catch (_: Exception) {
                    break
                }
            }
        }

        try {
            val sessionManager = MemorySessionManager()
            sessionManager.saveSession(
                UserSession(
                    accessToken = "old-access",
                    refreshToken = "old-refresh",
                    expiresIn = 3600,
                    tokenType = "bearer",
                    user = UserInfo(aud = "authenticated", id = "owner-1", email = "farmer@example.com")
                )
            )

            val client = createSupabaseClient("http://127.0.0.1:${server.localPort}", "anon-key") {
                install(Auth) {
                    this.sessionManager = sessionManager
                    codeVerifierCache = io.github.jan.supabase.auth.MemoryCodeVerifierCache()
                }
            }
            client.auth.awaitInitialization()

            val repo = SupabaseAuthRepositoryImpl(context, client)
            val deadline = System.currentTimeMillis() + 3_000L
            while (repo.authState.value is AuthState.Unauthenticated && System.currentTimeMillis() < deadline) {
                delay(20L)
            }

            // Transient 500 -> Offline
            returnStatus = 500
            returnBody = """{"error":"server_error"}"""
            val transientResult = repo.refreshSession()
            assertTrue(transientResult.isFailure)
            assertTrue("Expected Offline, got ${repo.authState.value}", repo.authState.value is AuthState.Offline)

            // Terminal 400 invalid_grant -> Error(REAUTHENTICATION_REQUIRED)
            returnStatus = 400
            returnBody = """{"error":"invalid_grant","error_description":"Invalid Refresh Token"}"""
            val terminalResult = repo.refreshSession()
            assertTrue(terminalResult.isFailure)
            val state = repo.authState.value
            assertTrue("Expected Error, got $state", state is AuthState.Error)
            assertEquals(AuthFailure(AuthFailureCode.REAUTHENTICATION_REQUIRED).message, (state as AuthState.Error).message)
        } finally {
            server.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun `signIn maps 400 and 401 responses to INVALID_CREDENTIALS and 500 to SIGN_IN_FAILED`() = runBlocking {
        var returnStatus = 400
        var returnBody = """{"error":"invalid_grant","error_description":"Invalid login credentials"}"""

        val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val executor = Executors.newSingleThreadExecutor()
        executor.submit {
            while (!server.isClosed) {
                try {
                    val socket = server.accept()
                    socket.use { s ->
                        val reader = s.getInputStream().bufferedReader()
                        var contentLength = 0
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.startsWith("Content-Length:", ignoreCase = true)) {
                                contentLength = line.substringAfter(":").trim().toIntOrNull() ?: 0
                            }
                            if (line.isEmpty()) break
                        }
                        if (contentLength > 0) {
                            val buf = CharArray(contentLength)
                            var read = 0
                            while (read < contentLength) {
                                val count = reader.read(buf, read, contentLength - read)
                                if (count <= 0) break
                                read += count
                            }
                        }
                        val bodyBytes = if (returnStatus == 401) ByteArray(0) else returnBody.toByteArray(Charsets.UTF_8)
                        val statusText = when (returnStatus) {
                            400 -> "Bad Request"
                            401 -> "Unauthorized"
                            422 -> "Unprocessable Entity"
                            else -> "Internal Server Error"
                        }
                        val response = "HTTP/1.1 $returnStatus $statusText\r\n" +
                            "Content-Type: application/json\r\n" +
                            "Content-Length: ${bodyBytes.size}\r\n" +
                            "Connection: close\r\n\r\n"
                        s.getOutputStream().write(response.toByteArray(Charsets.US_ASCII))
                        s.getOutputStream().write(bodyBytes)
                        s.getOutputStream().flush()
                    }
                } catch (_: Exception) {
                    break
                }
            }
        }

        try {
            val client = createSupabaseClient("http://127.0.0.1:${server.localPort}", "anon-key") {
                install(Auth) {
                    sessionManager = MemorySessionManager()
                    codeVerifierCache = io.github.jan.supabase.auth.MemoryCodeVerifierCache()
                }
            }
            client.auth.awaitInitialization()
            val repo = SupabaseAuthRepositoryImpl(context, client)

            returnStatus = 400
            returnBody = """{"error":"invalid_grant","error_description":"Invalid login credentials"}"""
            val result400 = repo.signIn("farmer@example.com", "wrong-pass")
            assertTrue(result400.isFailure)
            assertEquals(
                AuthFailureCode.INVALID_CREDENTIALS,
                (result400.exceptionOrNull() as? AuthFailure)?.code
            )

            returnStatus = 401
            returnBody = ""
            val result401 = repo.signIn("farmer@example.com", "wrong-pass")
            assertTrue(result401.isFailure)
            assertEquals(
                AuthFailureCode.INVALID_CREDENTIALS,
                (result401.exceptionOrNull() as? AuthFailure)?.code
            )

            returnStatus = 500
            returnBody = """{"error":"server_error"}"""
            val result500 = repo.signIn("farmer@example.com", "secret-pass")
            assertTrue(result500.isFailure)
            assertEquals(
                AuthFailureCode.SIGN_IN_FAILED,
                (result500.exceptionOrNull() as? AuthFailure)?.code
            )
        } finally {
            server.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun `signIn maps unreachable socket failure to NETWORK_ERROR`() = runBlocking {
        val closedPort = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val client = createSupabaseClient("http://127.0.0.1:$closedPort", "anon-key") {
            install(Auth) {
                sessionManager = MemorySessionManager()
                codeVerifierCache = io.github.jan.supabase.auth.MemoryCodeVerifierCache()
            }
        }
        client.auth.awaitInitialization()
        val repo = SupabaseAuthRepositoryImpl(context, client)

        val result = repo.signIn("farmer@example.com", "secret-pass")
        assertTrue(result.isFailure)
        assertEquals(
            AuthFailureCode.NETWORK_ERROR,
            (result.exceptionOrNull() as? AuthFailure)?.code
        )
    }
}
