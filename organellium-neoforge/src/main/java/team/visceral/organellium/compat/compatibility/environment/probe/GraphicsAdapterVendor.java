// [UPSTREAM via rebrand] (2026-08-28) - Original: org/embeddedt/embeddium/impl/compatibility/environment/probe/GraphicsAdapterVendor.java
// Organellium module: neoforge
package team.visceral.organellium.compat.compatibility.environment.probe;

import org.jetbrains.annotations.NotNull;

public enum GraphicsAdapterVendor {
    NVIDIA,
    AMD,
    INTEL,
    APPLE,
    UNKNOWN;

    @NotNull
    static GraphicsAdapterVendor identifyVendorFromString(String vendor) {
        if (vendor == null) return UNKNOWN;
        String v = vendor.toLowerCase(java.util.Locale.ROOT);
        if (vendor.startsWith("Advanced Micro Devices, Inc.") || v.contains("0x1002")) {
            return AMD;
        } else if (vendor.startsWith("NVIDIA") || v.contains("0x10de")) {
            return NVIDIA;
        } else if (vendor.startsWith("Intel") || v.contains("0x8086")) {
            return INTEL;
        } else if (vendor.startsWith("Apple") || v.contains("0x106b")) {
            return APPLE;
        }
        return UNKNOWN;
    }
}
