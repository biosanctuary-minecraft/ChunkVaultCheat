package com.chunkvault.autopilot;

/**
 * Landing strategy for {@link ElytraAutopilot}.
 */
public enum ElytraLandingMode {
    FAST_DIVE("fast_dive"),
    SPIRAL("spiral");

    private final String id;

    ElytraLandingMode(String id) {
        this.id = id;
    }

    public String id() {
        return id;
    }

    public static ElytraLandingMode byId(String id) {
        if (id != null) {
            for (ElytraLandingMode m : values()) {
                if (m.id.equalsIgnoreCase(id)) {
                    return m;
                }
            }
        }
        return FAST_DIVE;
    }

    public ElytraLandingMode next() {
        return this == FAST_DIVE ? SPIRAL : FAST_DIVE;
    }
}
