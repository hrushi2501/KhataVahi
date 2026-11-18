# Farmer Accounts (ખાતાવહી / KhataVahi) — Comprehensive Project Status & Architecture Specification

**Document Version:** 1.0.0
**Date:** 18 November 2026
**Target Platform:** Native Android (Min SDK 26, Target/Compile SDK 36)
**Architecture:** Clean Architecture + MVVM + Repository Pattern + Offline-First Room + Supabase Cloud Sync
**Primary Language:** Kotlin 2.0.21 (JVM 21) with ViewBinding and Material Design Components
**Localization:** Gujarati (ગુજરાતી) & Simple English (Bilingual High-Contrast Daylight UI)

> **Status and evidence:** This is an architecture/product description, not release qualification. The working tree contains substantial uncommitted changes. Room is the offline working projection and durable pending queue; Supabase PostgreSQL is authoritative for confirmed cloud records. Current implementation and verification limits are tracked in [IMPLEMENTATION_PROGRESS.md](IMPLEMENTATION_PROGRESS.md). On 18 Nov 2026 the integrated tree passed 160 debug and 160 release unit tests, both lint tasks, minified signed assembly and APK signature verification; an API 37 synthetic farm-bill encrypted backup/restore scenario also passed. Production behavior, same-key upgrade, remaining recovery/accessibility qualification and launch readiness are not established.

---

## Table of Contents
1. [Executive Summary & Purpose](#1-executive-summary--purpose)
2. [What the Application Does (Functional Capabilities)](#2-what-the-application-does-functional-capabilities)
3. [Architecture Overview & System Design](#3-architecture-overview--system-design)
   - [System Architecture (Clean Architecture + MVVM)](#system-architecture-clean-architecture--mvvm)
   - [Data Flow Diagram (Offline Write to Cloud Sync)](#data-flow-diagram-offline-write-to-cloud-sync)
   - [Auto-Sync & Conflict Resolution State Machine](#auto-sync--conflict-resolution-state-machine)
   - [Database Entity Relationship Diagram (ERD)](#database-entity-relationship-diagram-erd)
   - [Financial Ledger Balance Flow](#financial-ledger-balance-flow)
4. [Codebase Worktree & File-by-File Technical Breakdown](#4-codebase-worktree--file-by-file-technical-breakdown)
   - [Core Infrastructure (`com.farmeraccounts.core`)](#core-infrastructure)
   - [Domain Layer (`com.farmeraccounts.domain`)](#domain-layer)
   - [Data Layer (`com.farmeraccounts.data`)](#data-layer)
   - [Navigation (`com.farmeraccounts.navigation`)](#navigation)
   - [Presentation Layer (`com.farmeraccounts.presentation`)](#presentation-layer)
   - [Resources & Layouts (`app/src/main/res`)](#resources--layouts)
   - [Test Suite (`app/src/test` & `app/src/androidTest`)](#test-suite)
   - [Cloud & Database Migrations (`schemas/` & `supabase/`)](#cloud--database-migrations)
5. [Detailed Technical Mechanics: What, When, and How](#5-detailed-technical-mechanics-what-when-and-how)
   - [1. Financial Integrity & Mathematical Precision](#51-financial-integrity--mathematical-precision)
   - [2. Durable Outbox & Offline-First Mutation Engine](#52-durable-outbox--offline-first-mutation-engine)
   - [3. Background Auto-Sync Architecture](#53-background-auto-sync-architecture)
   - [4. Audited Corrections, Soft Deletes & Tombstones](#54-audited-corrections-soft-deletes--tombstones)
   - [5. Daylight UI, Accessibility & Dynamic Theme Switching](#55-daylight-ui-accessibility--dynamic-theme-switching)
6. [Verification, Quality Assurance & Build Readiness](#6-verification-quality-assurance--build-readiness)

---

## 1. Executive Summary & Purpose

**Farmer Accounts (ખાતાવહી / KhataVahi)** is a private, mission-critical single-owner Android accounting utility engineered for a commercial farmer and tractor contractor in Gujarat, India.

The owner operates agricultural machinery (a large 50HP+ tractor like Mahindra Sarpanch and a compact mini tractor) to provide custom hire services to local village farmers: plowing (*ખેડ*), rotavator tillage (*રોટાવેટર*), sowing (*વાવણી*), leveling (*સપાટ*), ridge making (*પાળા*), and general haulage/trolley work. In addition to customer contracting, the owner manages family-owned farm operations (*પોતાનું ખેતર*), including input purchases, equipment maintenance, fuel consumption, and general farm expenses.

### Core Product Tenets:
1. **Offline-first, with clear authority:** Room drives the offline UI and stores durable pending changes. Confirmed cloud records are authoritative in Supabase PostgreSQL. Records already available locally can be viewed and saved offline without waiting for network connectivity.
2. **Deterministic Integer Financials:** All money is stored as 64-bit integer paise (`Long`, where ₹1 = 100 paise). Floating-point math (`Float`, `Double`) is strictly prohibited to prevent financial rounding errors.
3. **Scaled Integer Agricultural Measurements:** Land area and service durations use scaled integers (e.g., 1 Vigha = 1,000 scaled units, allowing exact 3-decimal precision without float inaccuracies). Units match local Gujarat farming practices (Vigha, Guntha, Acre, Hours, Points).
4. **Durable Outbox & Cloud Sync:** All local changes generate immutable outbox mutations within the same local database transaction. Mutations are pushed to Supabase PostgreSQL with Row Level Security (RLS) via automatic debounced background syncing and WorkManager periodic scheduling.
5. **Sunlight-Optimized Bilingual Interface:** Built with Android Material Components and XML ViewBinding. Defaults to high-contrast Light Theme for outdoor sunlight visibility, features large touch targets (minimum 56dp height), large typography (minimum 18sp body), and bilingual text (Gujarati accompanied by simple English).

---

## 2. What the Application Does (Functional Capabilities)

| Module | What It Does | When It Is Done | How It Is Done |
| :--- | :--- | :--- | :--- |
| **Customer Khata (Accounts)** | Manages farmer customer profiles, father names, villages, and phone numbers. Tracks cumulative dues, payments, and credit balances. | When onboarding a customer or viewing their financial standing. | Stored in `customers` table with local UUID v4. Supports fuzzy search by Gujarati/English name, village, or phone. Balance calculated via `CalculateCustomerBalanceUseCase`. |
| **Work Logging** | Records custom tractor jobs: customer, tractor used, work type, date, quantity, rate per unit, and calculated total. | When fieldwork is completed or logged at the end of the day. | Form validates input using `NumericInputNormalizer`, computes `totalPaise = (quantityScaled * ratePerUnitPaise) / 1000` with Half-Up rounding, writes to Room `work_entries`, and enqueues an `OutboxEntity`. |
| **Payment Collection** | Records payments received from customers in cash, UPI, bank transfer, or check. Links to specific work entries or records open account advances. | Whenever a customer pays or advances money. | Atomically records payment in `payments` table. If linked to a work entry, verifies that the work entry belongs to that customer. Deducts from customer's outstanding balance. |
| **Expense Tracking** | Records operational tractor costs (Diesel, Repairs, Oil, Driver wages) and farm expenses (Seeds, Fertilizer, Pesticides, Electricity, Pipeline). | When money is spent on tractors or farm upkeep. | Stored in `expenses` table, optionally linked to a tractor. Categorized via `ExpenseCategory` enum with stable codes. Enqueues outbox mutation. |
| **Customer Ledger & Sharing** | Generates a chronological ledger statement of all work debits and payment credits with running balances. | When a customer asks for their account balance or payment receipt. | Formatted by `LedgerShareFormatter` into a clean bilingual WhatsApp/SMS plain-text message and dispatched via Android `Intent.ACTION_SEND`. |
| **Dashboard Analytics** | Computes real-time home metrics: Total Outstanding Due, Work Income, Payments Received, Customer Advances, and Total Expenses. | Continuously observed via Room `Flow` streams on `HomeFragment`. | Aggregated in `CalculateDashboardTotalsUseCase` across all un-deleted entries using checked integer addition. |
| **Background Auto-Sync** | Automatically syncs local database changes to Supabase cloud in the background without user intervention. | 1) On local data write (1.5s debounce)<br>2) On network reconnect<br>3) On app start/resume<br>4) Every 15 minutes via WorkManager. | `SyncManager` coordinates `OutboxSyncProcessor` (uploads local outbox batches) and `CloudHydrationManager` (pulls remote changes) using a coroutine `Mutex` for concurrency control. |
| **Audited Corrections & Deletions** | Allows editing or soft-deleting work, payments, expenses, and customers while preserving a complete audit trail. | When a farmer corrects an erroneous entry or cancels a job. | Marks records with `is_deleted = 1`, increments `version`, logs snapshot and reason to `deleted_logs` and `audit_logs`, and propagates soft deletes to the cloud. |
| **Theme & Localization** | Provides Light/Dark theme switching and Gujarati/English language selection. | Selected in Settings; persists across app reboots. | Stored in Android Jetpack DataStore via `ThemePreferencesRepository`. Theme applies immediately using `AppCompatDelegate.setDefaultNightMode()`. |

---

## 3. Architecture Overview & System Design

The application follows the **Clean Architecture** paradigm combined with the **Model-View-ViewModel (MVVM)** pattern and manual Dependency Injection (`AppContainer`).

```
                    ┌────────────────────────────────────────┐
                    │           PRESENTATION LAYER           │
                    │ Activities, Fragments, ViewModels, UI  │
                    └───────────────────┬────────────────────┘
                                        │ calls UseCases
                                        ▼
                    ┌────────────────────────────────────────┐
                    │              DOMAIN LAYER              │
                    │   Entities, Models, Business Rules,    │
                    │    Repository Interfaces, UseCases     │
                    └───────────────────┬────────────────────┘
                                        │ implements interfaces
                                        ▼
                    ┌────────────────────────────────────────┐
                    │               DATA LAYER               │
                    │  Repositories, Mappers, Preferences,   │
                    │      Sync Engine (Outbox + Worker)     │
                    └───────────────┬────────────────┬───────┘
                                    │                │
                    ┌───────────────▼──────┐  ┌──────▼───────────────┐
                    │   LOCAL DATA SOURCE  │  │  REMOTE DATA SOURCE  │
                    │  Room SQLite (Cache, │  │   Supabase Postgres  │
                    │   Outbox, Audit Log) │  │  (Auth, RPC, RLS)    │
                    └──────────────────────┘  └──────────────────────┘
```

---

### System Architecture (Clean Architecture + MVVM)

```mermaid
graph TD
    subgraph UI ["Presentation Layer (View & ViewModel)"]
        MainActivity["MainActivity (Navigation Host)"]
        HomeFrag["HomeFragment & HomeViewModel"]
        WorkFrag["AddWorkFragment & AddWorkViewModel"]
        CustFrag["CustomerDetailFragment & ViewModel"]
        PayFrag["RecordPaymentFragment & ViewModel"]
        SettingsFrag["SettingsFragment & SettingsViewModel"]
    end

    subgraph Domain ["Domain Layer (Business Logic)"]
        UC_AddWork["AddWorkUseCase"]
        UC_Balance["CalculateCustomerBalanceUseCase"]
        UC_Ledger["GetCustomerLedgerUseCase"]
        UC_Totals["CalculateDashboardTotalsUseCase"]
        UC_Pay["RecordPaymentUseCase"]
        UC_Delete["CorrectEntryUseCase"]
        RepoInterfaces["CustomerRepository, WorkRepository, PaymentRepository, ExpenseRepository"]
    end

    subgraph Data ["Data Layer (Repositories & Sync Engine)"]
        RepoImpls["WorkRepositoryImpl, CustomerRepositoryImpl, PaymentRepositoryImpl, ExpenseRepositoryImpl"]
        SyncMgr["SyncManager (Debounce & StateFlow)"]
        OutboxProc["OutboxSyncProcessor"]
        CloudHydrator["CloudHydrationManager"]
        SyncWorker["SyncWorker (WorkManager Background)"]
    end

    subgraph LocalDB ["Local Storage (Room SQLite - Source of Truth)"]
        AppDB[("AppDatabase v7")]
        Entities["Customers, Tractors, WorkEntries, Payments, Expenses"]
        OutboxTable["Outbox (sequence_id, entity_id, status)"]
        AuditTable["AuditLog & DeletedLog"]
    end

    subgraph RemoteCloud ["Remote Cloud (Supabase PostgreSQL)"]
        SupaAuth["Supabase Auth (Owner Session)"]
        SupaRPC["apply_sync_change() RPC"]
        SupaFeed["sync_changes / Tombstones"]
    end

    UI --> Domain
    Domain --> RepoInterfaces
    RepoImpls -.->|implements| RepoInterfaces
    RepoImpls --> AppDB
    RepoImpls --> OutboxTable
    SyncMgr --> OutboxProc
    SyncMgr --> CloudHydrator
    SyncWorker --> SyncMgr
    OutboxProc --> SupaRPC
    CloudHydrator --> SupaFeed
    SupaAuth --> SyncMgr
```

---

### Data Flow Diagram (Offline Write to Cloud Sync)

This sequence diagram illustrates how an offline financial write is committed locally and synced to the cloud:

```mermaid
sequenceDiagram
    autonumber
    actor Farmer as Farmer / Owner
    participant UI as AddWorkFragment
    participant VM as AddWorkViewModel
    participant UC as AddWorkUseCase
    participant Repo as WorkRepositoryImpl
    participant DB as Room AppDatabase
    participant Outbox as OutboxDao
    participant Sync as SyncManager
    participant Remote as Supabase Cloud

    Farmer->>UI: Inputs work details (Customer, Tractor, 4.5 Vigha, ₹800/Vigha)
    UI->>VM: submitWork(input)
    VM->>UC: execute(customerId, tractorId, workType, quantity, rate)
    Note over UC: Validates inputs, scales quantity (4,500),<br/>calculates total: ₹3,600.00 (360,000 paise)
    UC->>Repo: addWorkEntry(workEntry)

    rect rgb(235, 245, 235)
        Note over Repo, DB: Transactional Write (Atomic)
        Repo->>DB: INSERT INTO work_entries (id, customer_id, total_paise, version=1, ...)
        Repo->>Outbox: INSERT INTO outbox (entity_type='WORK', entity_id=UUID, operation='INSERT')
    end

    Repo-->>VM: Result.success(workEntry)
    VM-->>UI: Show success confirmation, navigate back
    Note over Farmer, UI: Entry is saved locally instantly!

    par Continuous Observation
        Outbox->>Sync: getLatestSequenceFlow() triggers
        Note over Sync: Schedules debounced sync (1500ms)
    end

    opt Network Available & Authenticated
        Sync->>Sync: syncMutex.tryLock()
        Sync->>Remote: processPending() -> apply_sync_change(workEntry)
        Remote-->>Sync: 200 OK (server_version=1)
        Sync->>Outbox: updateStatus(sequence_id, status='CONFIRMED')
        Sync->>DB: recordSyncVersion(entity_id, version=1)
        Sync-->>UI: SyncStatus.Idle(lastSync=Now, pending=0)
    end
```

---

### Auto-Sync & Conflict Resolution State Machine

```mermaid
stateDiagram-v2
    [*] --> Idle: App Launch / Database Ready

    state Idle {
        [*] --> WaitingForChange
        WaitingForChange --> PendingQueued: Outbox Insert Detected
    }

    Idle --> Debouncing: scheduleDebouncedAutoSync(1500ms)
    Idle --> Syncing: WorkManager 15m Periodic Trigger
    Idle --> Syncing: Network Reconnected

    Debouncing --> Syncing: Timer Expires & Has Network
    Debouncing --> Offline: No Network Connectivity

    state Syncing {
        [*] --> CheckAuth
        CheckAuth --> Offline: Not Authenticated / Refresh Failed
        CheckAuth --> UploadOutbox: Authenticated Owner

        state UploadOutbox {
            [*] --> FetchPendingBatch
            FetchPendingBatch --> SendToSupabase: apply_sync_change RPC
            SendToSupabase --> ConfirmLocalOutbox: Success (200)
            SendToSupabase --> MarkRetryableError: Network / 5xx Error
            SendToSupabase --> ConflictRecovery: Stale Version / 409 Conflict
        }

        UploadOutbox --> DownloadPull: Outbox Clean / Hydration Triggered

        state DownloadPull {
            [*] --> PullChangesFeed: get_sync_changes(cursor)
            PullChangesFeed --> ApplyLocalReconciliation: Remote Updates Applied
            ApplyLocalReconciliation --> PullMorePages: has_more == true
            ApplyLocalReconciliation --> PullComplete: has_more == false
        }
    }

    Syncing --> Idle: Sync Succeeded (SyncStatus.Idle)
    Syncing --> Error: Unrecoverable Error (SyncStatus.Error)
    Syncing --> Offline: Device Goes Offline (SyncStatus.Offline)

    Offline --> Debouncing: Network Regained
    Error --> Debouncing: New Mutation or Retry Triggered
```

---

### Database Entity Relationship Diagram (ERD)

```mermaid
erDiagram
    CUSTOMERS ||--o{ WORK_ENTRIES : "hires tractor for"
    CUSTOMERS ||--o{ PAYMENTS : "makes"
    TRACTORS ||--o{ WORK_ENTRIES : "performed by"
    TRACTORS ||--o{ EXPENSES : "incurred on"
    WORK_ENTRIES ||--o| PAYMENTS : "optionally settles"

    CUSTOMERS {
        string id PK "RFC 4122 UUID"
        string name "Customer Full Name"
        string nickname "Village Alias / Nickname"
        string father_name "Father's Name"
        string village "Village Name"
        string phone "10-digit Phone"
        int created_at "Epoch Millis"
        int updated_at "Epoch Millis"
        int version "Optimistic Lock Version"
        int is_deleted "Soft Delete Flag (0/1)"
    }

    TRACTORS {
        string id PK "Deterministic UUID v5"
        string display_name "Bilingual Name (Big/Mini)"
        string model "Make & Model (Mahindra)"
        string type "BIG or MINI"
        int created_at "Epoch Millis"
        int updated_at "Epoch Millis"
        int version "Record Version"
        int is_deleted "Soft Delete Flag (0/1)"
    }

    WORK_ENTRIES {
        string id PK "UUID v4"
        string customer_id FK "References CUSTOMERS(id)"
        string tractor_id FK "References TRACTORS(id)"
        string work_type "PLOWING, ROTAVATOR, SOWING, etc."
        int date "Epoch Millis of Work"
        int quantity_scaled "Area or Hours * 1000"
        string quantity_unit "VIGHA, GUNTHA, ACRE, HOURS, POINTS"
        int rate_per_unit_paise "Integer Paise per Unit"
        int total_paise "Exact Calculated Integer Paise"
        string notes "Optional Remarks"
        int created_at "Epoch Millis"
        int updated_at "Epoch Millis"
        int version "Record Version"
        int is_deleted "Soft Delete Flag (0/1)"
    }

    PAYMENTS {
        string id PK "UUID v4"
        string customer_id FK "References CUSTOMERS(id)"
        string work_entry_id FK "Optional References WORK_ENTRIES(id)"
        int amount_paise "Integer Paise Received"
        int payment_date "Epoch Millis of Payment"
        string payment_method "CASH, UPI, BANK_TRANSFER, CHECK"
        string notes "Optional Remarks"
        int created_at "Epoch Millis"
        int updated_at "Epoch Millis"
        int version "Record Version"
        int is_deleted "Soft Delete Flag (0/1)"
    }

    EXPENSES {
        string id PK "UUID v4"
        string tractor_id FK "Optional References TRACTORS(id)"
        string category "DIESEL, REPAIRS, OIL, WAGES, etc."
        int amount_paise "Integer Paise Spent"
        int expense_date "Epoch Millis of Expense"
        string notes "Optional Remarks"
        int created_at "Epoch Millis"
        int updated_at "Epoch Millis"
        int version "Record Version"
        int is_deleted "Soft Delete Flag (0/1)"
    }

    OUTBOX {
        int sequence_id PK "Auto-increment Sequence"
        string entity_type "CUSTOMER, TRACTOR, WORK, PAYMENT, EXPENSE"
        string entity_id "Target UUID"
        string operation_type "INSERT, UPDATE, DELETE"
        int created_at "Epoch Millis"
        int retry_count "Number of Failed Attempts"
        string sync_status "PENDING, UPLOADING, CONFIRMED, FAILED"
        string last_error "Error message if failed"
    }

    DELETED_LOGS {
        string id PK "UUID v4"
        string entity_type "Entity Table Name"
        string entity_id "Deleted Record UUID"
        string snapshot_json "Full JSON state prior to deletion"
        string reason "Audited Deletion Reason"
        int timestamp "Epoch Millis"
    }
```

---

### Financial Ledger Balance Flow

```mermaid
flowchart TD
    Start([Query Customer Ledger]) --> FetchWork[Fetch Active Work Entries]
    Start --> FetchPayments[Fetch Active Payments]

    FetchWork --> SumWork[Sum total_paise of all work entries]
    FetchPayments --> SumPayments[Sum amount_paise of all payments]

    SumWork --> Calculate{"Net Balance = Total Work - Total Payments"}
    SumPayments --> Calculate

    Calculate -->|Net Balance > 0| Outstanding["Outstanding Due (લેવાના બાકી)"]
    Calculate -->|Net Balance < 0| Advance["Customer Advance (જમા / એડવાન્સ)"]
    Calculate -->|Net Balance == 0| Settled["Account Settled (ચૂકતે હિસાબ)"]

    Outstanding --> Display[Display on Customer Detail & Home Dashboard]
    Advance --> Display
    Settled --> Display
```

---

## 4. Codebase Worktree & File-by-File Technical Breakdown

### Core Infrastructure

#### `com.farmeraccounts.core.di.AppContainer.kt`
- **Role:** Manual Dependency Injection container providing application-scoped singletons without Hilt/Dagger reflection overhead.
- **Key Fields & Initializations:**
  - `database: AppDatabase`: Singleton Room instance configured with migrations `1->2`, `2->3`, `3->4`.
  - `themePreferencesRepository: ThemePreferencesRepository`: DataStore repository for Light/Dark mode.
  - `supabaseClient: SupabaseClient?`: Configured from `local.properties`/`secrets.properties`.
  - `authRepository: AuthRepository`: `SupabaseAuthRepositoryImpl` instance.
  - `customerRepository`, `workRepository`, `paymentRepository`, `expenseRepository`, `tractorRepository`: Concrete repository instances.
  - `syncManager: SyncManager`: Orchestrates auto-sync, outbox processor, and cloud hydrator.
  - Domain Use Cases: `AddWorkUseCase`, `CalculateCustomerBalanceUseCase`, `GetCustomerLedgerUseCase`, `CalculateDashboardTotalsUseCase`, `RecordPaymentUseCase`, `RecordExpenseUseCase`, `AddCustomerUseCase`, `CorrectEntryUseCase`.
- **How It Works:** Lazily initializes components on application startup and injects them into ViewModels via `ViewModelFactory`.

#### `com.farmeraccounts.core.network.SupabaseClientProvider.kt`
- **Role:** Factory that builds and configures the `io.github.jan.supabase.SupabaseClient`.
- **Method `createClient(url: String, publishableKey: String): SupabaseClient`:**
  - Configures `Auth` plugin with Ktor HTTP client.
  - Installs `Postgrest` plugin for RPC calls and table queries.
  - Validates that the URL uses HTTPS and the publishable key starts with `sb_publishable_` (enforcing zero secret-key exposure).

#### `com.farmeraccounts.core.theme.ThemeMode.kt`
- **Role:** Domain enum and helper for theme settings.
- **Values:** `LIGHT` (default, high contrast daylight), `DARK` (explicit nighttime toggle), `SYSTEM`.
- **Method `toNightMode(): Int`:** Maps `ThemeMode` to `AppCompatDelegate.MODE_NIGHT_NO`, `MODE_NIGHT_YES`, or `MODE_NIGHT_FOLLOW_SYSTEM`.

#### `com.farmeraccounts.core.util.FinancialFormatters.kt`
- **Role:** Standardized currency and financial string formatting.
- **Methods:**
  - `formatPaiseToRupees(paise: Long): String`: Formats paise into Indian Rupee standard format (e.g., `360000` -> `"₹ 3,600.00"`).
  - `formatPaiseToRupeesCompact(paise: Long): String`: Compact representation without decimals for whole rupee values (`"₹ 3,600"`).
  - `parseRupeesToPaise(input: String): Long`: Converts user text input into exact integer paise using checked mathematical operations.

#### `com.farmeraccounts.core.util.NumericInputNormalizer.kt`
- **Role:** Normalizes bilingual Gujarati and English numerals and sanitizes keyboard inputs.
- **Method `normalizeDigits(input: String): String`:**
  - Converts Gujarati numerals (`૦, ૧, ૨, ૩, ૪, ૫, ૬, ૭, ૮, ૯`) into standard ASCII digits (`0-9`).
  - Cleans up duplicate decimal points and invalid characters.

#### `com.farmeraccounts.core.util.ScaledQuantity.kt`
- **Role:** Encapsulates high-precision land and duration quantities using scaled integers (`Long` scaled by 1,000).
- **Methods:**
  - `fromDisplayString(input: String): ScaledQuantity`: Parses strings like `"4.5"` into `4500` scaled units.
  - `toDisplayString(): String`: Converts `4500` into `"4.50"` or `"4.5"`.
  - `multiplyByRate(ratePaise: Long): Long`: Calculates total paise with Half-Up deterministic rounding: `((quantityScaled * ratePaise) + 500) / 1000`.

#### `com.farmeraccounts.core.util.LedgerShareFormatter.kt`
- **Role:** Generates formatted WhatsApp/SMS ledger statements.
- **Method `formatCustomerStatement(customer, ledger, totals): String`:**
  - Produces a high-clarity bilingual summary of the customer's account: customer details, work breakdown, payments credited, and final balance due.

#### `com.farmeraccounts.core.util.CustomerMatching.kt`
- **Role:** Search and filtering algorithm for customer selection.
- **Method `matchesCustomer(customer: Customer, query: String): Boolean`:**
  - Matches across name, nickname (*ઉપનામ*), father's name (*પિતાનું નામ*), village (*ગામ*), and phone number with case-insensitive and transliteration-tolerant filtering.

---

### Domain Layer

#### Models (`com.farmeraccounts.domain.model.*`)
- **`Customer.kt`:** Represents a customer entity (id, name, nickname, fatherName, village, phone, version, isDeleted).
- **`Tractor.kt`:** Represents a farm tractor (id, displayName, model, type: `BIG` or `MINI`, version, isDeleted).
- **`WorkEntry.kt`:** Represents a completed job (id, customerId, tractorId, workType, date, quantityScaled, quantityUnit, ratePerUnitPaise, totalPaise, notes, version, isDeleted).
- **`Payment.kt`:** Represents a cash/online collection (id, customerId, workEntryId, amountPaise, paymentDate, paymentMethod, notes, version, isDeleted).
- **`Expense.kt`:** Represents a farm or machinery expense (id, tractorId, category: `ExpenseCategory`, amountPaise, expenseDate, notes, version, isDeleted).
- **`CustomerLedger.kt`:** Value object holding the customer's chronological transaction history and running balances.
- **`CustomerBalance.kt`:** Aggregates a customer's total work charges, total payments, and net outstanding/advance balance.
- **`DashboardTotals.kt`:** Aggregates global metrics for the home screen.
- **`QuantityUnit.kt`:** Enum supporting `VIGHA`, `GUNTHA`, `ACRE`, `HOURS`, `POINTS`.
- **`WorkType.kt`:** Enum supporting agricultural tasks (`PLOWING`, `ROTAVATOR`, `SOWING`, `LEVELING`, `RIDGE_MAKING`, `TROLLEY_HAULAGE`, `OTHER`).
- **`ExpenseCategory.kt`:** Enum supporting operating and farm categories (`DIESEL`, `REPAIR_PARTS`, `LABOR`, `OIL_LUBRICANT`, `IMPLEMENT_MAINTENANCE`, `FARM_SEEDS`, `FARM_FERTILIZER`, `FARM_PESTICIDE`, `FARM_ELECTRICITY`, `OTHER`).

#### Repository Interfaces (`com.farmeraccounts.domain.repository.*`)
- **`CustomerRepository.kt`:** Reactive and suspending contracts for customer CRUD and querying.
- **`WorkRepository.kt`:** Contracts for adding, updating, soft-deleting, and streaming work entries.
- **`PaymentRepository.kt`:** Contracts for payment collection and linking to work entries.
- **`ExpenseRepository.kt`:** Contracts for expense tracking and tractor expense aggregation.
- **`TractorRepository.kt`:** Contracts for tractor fleet management and seeding.
- **`AuthRepository.kt`:** Contracts for Supabase authentication, session monitoring, and offline credentials.

#### Use Cases (`com.farmeraccounts.domain.usecase.*`)
- **`AddWorkUseCase.kt`:** Validates work entries, computes exact half-up totals in paise, ensures foreign-key references exist, and saves through `WorkRepository`.
- **`RecordPaymentUseCase.kt`:** Validates payment amounts, verifies customer association for work-linked payments, and records payments.
- **`RecordExpenseUseCase.kt`:** Validates expense inputs, associates tractor where applicable, and records expenses.
- **`CalculateCustomerBalanceUseCase.kt`:** Calculates `totalWorkPaise`, `totalPaymentPaise`, and `netBalancePaise` for a given customer.
- **`GetCustomerLedgerUseCase.kt`:** Combines work entries and payments into a chronological ledger with accurate running balances.
- **`CalculateDashboardTotalsUseCase.kt`:** Computes dashboard totals using checked 64-bit integer addition.
- **`CorrectEntryUseCase.kt`:** Handles audited corrections and soft deletions, recording audit trail snapshots.
- **`AddCustomerUseCase.kt`:** Validates and creates new customer records.

---

### Data Layer

#### Database & DAOs (`com.farmeraccounts.data.local.db.*`)
- **`AppDatabase.kt`:** Abstract Room database declaring all DAOs, companion migration objects (`MIGRATION_1_2`, `MIGRATION_2_3`, `MIGRATION_3_4`), and seed tractor UUIDs.
- **DAOs:**
  - `CustomerDao.kt`: Customer queries, reactive Flow streams, search filters.
  - `WorkEntryDao.kt`: Work entry CRUD, customer-specific work streams, date range filters.
  - `PaymentDao.kt`: Payment CRUD, customer payments, linked work settlements.
  - `ExpenseDao.kt`: Expense CRUD, category breakdowns, tractor cost queries.
  - `TractorDao.kt`: Tractor queries and pre-seeded fleet records.
  - `OutboxDao.kt`: Durable outbox management, sequence tracking, status updates, pending counts.
  - `AuditLogDao.kt`: Append-only audit logging for edits and corrections.
  - `DeletedLogDao.kt`: Tombstone storage preserving JSON snapshots of deleted records.
  - `UploadAttemptDao.kt`: Tracks in-flight mutation requests for replay protection.
  - `SyncVersionDao.kt`: Tracks server version numbers for optimistic concurrency.

#### Repository Implementations (`com.farmeraccounts.data.repository.*`)
- **`CustomerRepositoryImpl.kt`:** Implements `CustomerRepository`. Writes to `customerDao` and enqueues to `outboxDao` in Room transactions.
- **`WorkRepositoryImpl.kt`:** Implements `WorkRepository`. Validates tractor and customer relations, computes totals, writes work entries, and logs mutations.
- **`PaymentRepositoryImpl.kt`:** Implements `PaymentRepository`. Enforces that payments linked to work entries belong to the same customer.
- **`ExpenseRepositoryImpl.kt`:** Implements `ExpenseRepository`. Handles farm and machinery expenses.
- **`TractorRepositoryImpl.kt`:** Implements `TractorRepository`. Manages deterministic seed tractors and custom machinery.
- **`SupabaseAuthRepositoryImpl.kt`:** Implements `AuthRepository`. Interacts with Supabase GoTrue Auth, handles offline cached tokens, and exposes `authState: StateFlow<AuthState>`.

#### Synchronization Engine (`com.farmeraccounts.data.sync.*`)
- **`SyncManager.kt`:** Central sync coordinator. Observes Room outbox sequences, network callbacks, and auth states. Debounces auto-sync triggers and coordinates uploads/downloads with mutex locks.
- **`SyncWorker.kt`:** Android `CoroutineWorker` scheduled with `WorkManager` for guaranteed 15-minute periodic background syncing with network constraints.
- **`OutboxSyncProcessor.kt`:** Batches local pending mutations, serializes them to JSON DTOs, and sends them to Supabase `apply_sync_change` RPC. Handles recovery of deleted foreign-key dependencies.
- **`CloudHydrationManager.kt`:** Pulls incremental changes from Supabase `sync_changes` table using cursor pagination. Reconciles remote rows with local Room entities using version checks.
- **`SyncPolicy.kt` & `SyncRunPreferences.kt`:** Implements throttling, backoff policies, and per-owner sync run preferences.

---

### Presentation Layer

#### Navigation (`com.farmeraccounts.navigation.Navigator.kt`)
- Interface defining all navigation actions: `navigateToHome()`, `navigateToWorkList()`, `navigateToAddWork()`, `navigateToCustomerList()`, `navigateToCustomerDetail(customerId)`, `navigateToAddCustomer()`, `navigateToRecordPayment(customerId, workId)`, `navigateToRecordExpense()`, `navigateToSettings()`, `navigateToHistory()`, `navigateBack()`.

#### Activities & Fragments (`com.farmeraccounts.presentation.*`)
- **`MainActivity.kt`:** Single activity hosting the entire UI. Manages `BottomNavigationView`, top `MaterialToolbar`, dynamic title updates, and back-stack handling via `Navigator`. Dispatches auto-sync checks on `onResume()`.
- **`HomeFragment.kt` & `HomeViewModel.kt`:** Displays greeting, total outstanding dues, work revenue, payments collected, advances, and recent activity list. Offers quick action buttons to Add Work, Add Payment, and Add Expense.
- **`WorkListFragment.kt` & `WorkListViewModel.kt`:** Displays paginated list of all work entries with customer names, tractor used, area/hours, and payment status.
- **`AddWorkFragment.kt` & `AddWorkViewModel.kt`:** Comprehensive form for logging tractor jobs. Features customer search autocomplete, tractor picker, work type selector, scaled area input, rate per unit, and real-time total preview.
- **`CustomerListFragment.kt` & `CustomerListViewModel.kt`:** Searchable list of all customer accounts displaying village names and current net balance badges (Red for Due, Green for Advance).
- **`CustomerDetailFragment.kt` & `CustomerDetailViewModel.kt`:** Full account ledger view for a specific farmer. Shows outstanding balance, total work, total payments, action buttons to call, add payment, add work, or share ledger on WhatsApp.
- **`AddEditCustomerFragment.kt` & `AddEditCustomerViewModel.kt`:** Form for creating or updating a customer profile with Gujarati and English field validation.
- **`RecordPaymentFragment.kt` & `RecordPaymentViewModel.kt`:** Form for logging payment collections. Supports selecting customer, optional work-entry link, payment method (Cash/UPI/Bank/Check), and notes.
- **`RecordExpenseFragment.kt` & `RecordExpenseViewModel.kt`:** Form for logging operational and farm costs with category selector and optional tractor allocation.
- **`SettingsFragment.kt` & `SettingsViewModel.kt`:** Displays app language radio selector, Dark Mode switch, owner authentication status, sync status with real-time pending outbox count, and "Sync Now" button.
- **`DeleteRecordDialog.kt` & `RecordDeletionViewModel.kt`:** Reusable confirmation dialog requiring an audited reason before soft-deleting any record.

---

## 5. Detailed Technical Mechanics: What, When, and How

### 5.1 Financial Integrity & Mathematical Precision

#### What is Done:
Every financial transaction is computed and stored using exact 64-bit integer paise (`Long`). Land measurements and work hours use 1,000-scaled integers.

#### When is it Done:
During work calculation, payment entry, expense recording, and dashboard aggregate calculation.

#### How is it Done:
1. **Input Normalization:** `NumericInputNormalizer.normalizeDigits()` replaces Gujarati numerals (`૧૨૩`) with standard ASCII digits (`123`).
2. **Deterministic Scaling:** An area of `2.50 Vigha` is parsed as `2500L` scaled units.
3. **Half-Up Rounding Algorithm:**
   $$\text{totalPaise} = \left\lfloor \frac{(\text{quantityScaled} \times \text{ratePerUnitPaise}) + 500}{1000} \right\rfloor$$
   This prevents rounding drift across thousands of entries.
4. **Checked Arithmetic:** Aggregations in `CalculateDashboardTotalsUseCase` verify that additions do not overflow 64-bit integer bounds (`Math.addExact`).

---

### 5.2 Durable Outbox & Offline-First Mutation Engine

#### What is Done:
When a record is created, edited, or soft-deleted, it is committed to local Room storage immediately, and an outbox mutation entry is created atomically.

#### When is it Done:
Inside the repository write methods (`addWorkEntry`, `recordPayment`, `updateCustomer`, `softDeleteRecord`).

#### How is it Done:
```kotlin
// Example from WorkRepositoryImpl.kt
database.withTransaction {
    workEntryDao.insert(workEntry.toEntity())
    outboxDao.insert(
        OutboxEntity(
            entityType = "WORK",
            entityId = workEntry.id,
            operationType = "INSERT",
            createdAt = System.currentTimeMillis(),
            syncStatus = "PENDING"
        )
    )
}
```
If the app crashes or loses power immediately after saving, the outbox entry guarantees that the record will be pushed to the cloud as soon as the app reopens and regains internet access.

---

### 5.3 Background Auto-Sync Architecture

#### What is Done:
Synchronizes local data with Supabase PostgreSQL without requiring the farmer to manually press "Sync Now".

#### When is it Done:
1. **Debounced Local Mutations (1.5s):** Whenever `outboxDao.getLatestSequenceFlow()` emits a new sequence number.
2. **Network Reconnection:** When Android's `ConnectivityManager` detects that the device has come online.
3. **App Startup & Foreground Resume:** When `FarmerAccountsApp.onCreate()` and `MainActivity.onResume()` are triggered.
4. **WorkManager Periodic Schedule:** Scheduled every 15 minutes with `NetworkType.CONNECTED` constraint.

#### How is it Done:
- **Concurrency Safety:** `SyncManager.performSync()` acquires a coroutine `Mutex` (`syncMutex.tryLock()`). If a sync is already running, duplicate requests return immediately without thread contention.
- **Push Pipeline (`OutboxSyncProcessor`):**
  1. Queries all `PENDING` outbox entries ordered by `sequence_id ASC`.
  2. Maps entities to `@Serializable` network DTOs via `DtoMapper.kt`.
  3. Executes Supabase RPC `apply_sync_change` passing the mutation payload, expected base version, and owner ID.
  4. Upon server confirmation (200 OK), marks the outbox entry as `CONFIRMED` and updates `sync_versions` table.
- **Pull Pipeline (`CloudHydrationManager`):**
  1. Calls Supabase RPC `get_sync_changes` passing the last confirmed change sequence cursor.
  2. Deserializes remote updates and tombstones.
  3. Reconciles remote rows with local Room records: if remote `version >= local.version`, updates the local Room database; if local record has un-synced edits, marks conflict for user review.

---

### 5.4 Audited Corrections, Soft Deletes & Tombstones

#### What is Done:
Financial records are never deleted with destructive `DELETE FROM table` queries. They are soft-deleted with an audited explanation.

#### When is it Done:
When the user deletes a customer, work entry, payment, or expense via `DeleteRecordDialog`.

#### How is it Done:
1. Prompts the farmer for a mandatory deletion reason (e.g., "Entered wrong amount", "Customer cancelled").
2. Serializes the current entity state to a JSON snapshot string.
3. In a single Room transaction:
   - Sets `is_deleted = 1` and increments `version = version + 1`.
   - Inserts record into `deleted_logs` with snapshot JSON, timestamp, and reason.
   - Inserts record into `audit_logs` table.
   - Enqueues a `DELETE` operation in `outbox`.
4. Pushes soft delete to Supabase, which stores a tombstone in `tombstones` table so other devices delete the projection without violating foreign-key constraints.

---

### 5.5 Daylight UI, Accessibility & Dynamic Theme Switching

#### What is Done:
Ensures readable UI under direct Gujarat midday sun while supporting nighttime use.

#### When is it Done:
Rendered on all screens; theme dynamically toggled in Settings.

#### How is it Done:
- **Default Theme:** Light theme (`ThemeMode.LIGHT`) with dark green primary brand colors (`#1B5E20`), high-contrast dark text (`#1C1B1F`), and clean white card backgrounds (`#FFFFFF`).
- **Typography & Touch Targets:** All body text is styled with a minimum of 18sp (`TextAppearance.Material3.BodyLarge`), titles with 22sp-28sp, and buttons/clickable rows have minimum touch dimensions of 56dp height.
- **Persistence & Immediate Application:** Theme choice is stored in Jetpack DataStore (`ThemePreferencesRepository`). Toggling Dark Mode calls `AppCompatDelegate.setDefaultNightMode()` immediately without requiring an application restart.

---

## 6. Verification, Quality Assurance & Build Readiness

The application has undergone verification across compilation, unit testing, schema migrations, and real emulator runs.

### Test Execution Summary
- **Gradle Command:** `./gradlew testDebugUnitTest`
- **Historical result:** **102 passed, 0 skipped, 0 failed** on an earlier snapshot. This does not describe the current tree; see [IMPLEMENTATION_PROGRESS.md](IMPLEMENTATION_PROGRESS.md) for the dated integrated result.

| Test Class | Focus & Verification |
| :--- | :--- |
| `FinancialLogicTest.kt` | Validates integer paise math, 1000-scaled quantity conversions, half-up rounding, customer balance calculation, advance handling, and dashboard totals. |
| `RoomDatabaseIntegrationTest.kt` | Tests Robolectric in-memory SQLite transactions, customer and work entry inserts, and foreign-key cascades. |
| `RoomMigration2To3Test.kt` | Verifies non-destructive SQLite migration from schema v2 to v3, ensuring seed tractor UUID migration and foreign-key preservation. |
| `RoomMigration3To4Test.kt` | Verifies migration adding `deleted_logs`, `upload_attempts`, and `sync_versions` tables. |
| `SyncManagerAutoSyncTest.kt` | Verifies outbox pending count observation, auto-sync debounce scheduling, offline fallback, and unauthenticated state handling. |
| `OutboxSyncProcessorTest.kt` | Tests outbox batching, RPC payload construction, and retry policies. |
| `LedgerShareFormatterTest.kt` | Verifies plain-text bilingual statement generation for WhatsApp/SMS sharing. |
| `CustomerMatchingTest.kt` | Tests Gujarati and English fuzzy name and village matching. |
| `NumericInputNormalizerTest.kt` | Validates Gujarati numeral translation and decimal normalization. |
| `ThemeModeTest.kt` | Verifies DataStore theme mode mapping to AppCompat night modes. |

### Build & Release Readiness
- **Compile & Lint:** `assembleDebug` and `lintDebug` pass cleanly.
- **Database Schema Validation:** Room schema JSONs (`1.json`, `2.json`, `3.json`, `4.json`) are exported in `schemas/` and tracked in version control.
- **Security Check:** Zero secrets or service-role keys are packaged into the APK. Only public Supabase configuration is loaded through `secrets.properties` / build configurations.
- **Device Emulation:** Deployed and verified on `emulator-5554` running `Medium_Phone_API_37.0` (ARM64 Android 14+).

---
*End of Documentation. Generated for Farmer Accounts (KhataVahi).*
