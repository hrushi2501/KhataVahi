package com.farmeraccounts.domain.model

enum class ExpenseCategory(val gujarati: String, val english: String) {
    DIESEL("ડીઝલ", "Diesel"),
    MAINTENANCE("સર્વિસ", "Maintenance"),
    REPAIRS("રિપેરિંગ", "Repairs"),
    SPARE_PARTS("સ્પેરપાર્ટ્સ", "Spare Parts"),
    LABOR_SALARY("ડ્રાઇવર / મજૂરી પગાર", "Driver / Labor Salary"),
    OIL_GREASE("ઓઇલ અને ગ્રીસ", "Oil & Grease"),
    INSURANCE_TAX("વીમો / ટેક્સ", "Insurance & Tax"),
    SEEDS("બિયારણ / છોડ", "Seeds / plants"),
    FERTILIZER("ખાતર", "Fertilizer / manure"),
    CROP_PROTECTION("પાક સંરક્ષણ", "Crop protection"),
    FARM_LABOUR("ખેત મજૂરી", "Farm labour"),
    HIRED_MACHINERY("ભાડાનું મશીન", "Hired machinery"),
    IRRIGATION("સિંચાઈ / પાણી", "Irrigation / water"),
    HARVESTING("લણણી / થ્રેશિંગ", "Harvesting"),
    ELECTRICITY("વીજળી બિલ", "Electricity"),
    TRANSPORT("પરિવહન", "Transport"),
    PIPELINE("પાઇપલાઇન સુધારો", "Pipeline improvement"),
    PUMP_MOTOR("પંપ / મોટર", "Pump / motor"),
    ELECTRICAL_INSTALLATION("વીજ સ્થાપન", "Electrical installation"),
    EQUIPMENT_TOOLS("સાધનો", "Equipment / tools"),
    LAND_IMPROVEMENT("ખેત સુધારો", "Farm improvement"),
    OTHER("અન્ય ખર્ચ", "Other Expense");

    fun bilingualTitle(): String = com.farmeraccounts.core.util.DisplayLanguage.text(gujarati, english)

    companion object {
        fun fromString(value: String?): ExpenseCategory {
            return entries.firstOrNull { it.name.equals(value, ignoreCase = true) } ?: throw IllegalArgumentException("Unsupported expense category: $value")
        }
    }
}

