package app.universal.patch.manager.patcher.runtime

/** MIUI and HyperOS can reclaim UPM's secondary patcher service during a screen-off run. */
internal fun useManagerJvmSupervisor(manufacturer: String, brand: String): Boolean =
    manufacturer.equals("Xiaomi", ignoreCase = true) ||
        brand.equals("Xiaomi", ignoreCase = true) ||
        brand.equals("Redmi", ignoreCase = true) ||
        brand.equals("POCO", ignoreCase = true)
