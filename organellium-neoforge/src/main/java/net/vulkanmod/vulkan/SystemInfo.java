package net.vulkanmod.vulkan;

import oshi.hardware.CentralProcessor;

public class SystemInfo {
    public static final String cpuInfo;

    static {
        String name = null;
        try {
            CentralProcessor centralProcessor = new oshi.SystemInfo().getHardware().getProcessor();
            name = centralProcessor.getProcessorIdentifier().getName();
        } catch (Throwable ignored) {
            // OSHI/JNA can fail on stripped JVMs or unusual platforms; fall back to arch.
        }
        if (name == null || name.isBlank()) {
            name = System.getProperty("os.arch", "unknown");
        }
        cpuInfo = name.replaceAll("\\s+", " ").trim();
    }
}
