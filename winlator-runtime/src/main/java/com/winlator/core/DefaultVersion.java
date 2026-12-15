package com.winlator.core;

/** Runtime component versions retained for the Schlen console-only fork. */
public abstract class DefaultVersion {
    public static final String BOX64 = "0.4.4";

    public static String valueOf(String name) {
        return "BOX64".equalsIgnoreCase(name) ? BOX64 : "0.0";
    }
}
