package com.chunkvault.autopilot;

public enum ElytraFlightMode {
    ROCKETS("rockets"),
    GLIDE_HYBRID("glide_hybrid");

    private final String id;

    ElytraFlightMode(String id) {
        this.id = id;
    }

    public String id() {
        return id;
    }

    public static ElytraFlightMode byId(String id) {
        if (id != null) {
            for (ElytraFlightMode m : values()) {
                if (m.id.equalsIgnoreCase(id)) {
                    return m;
                }
            }
        }
        return ROCKETS;
    }

    public ElytraFlightMode next() {
        return this == ROCKETS ? GLIDE_HYBRID : ROCKETS;
    }
}
