package com.chunkvault.autopilot;

public enum RouteMode {
    SPIRAL("spiral"),
    SNAKE("snake"),
    GAPS("gaps"),
    STRUCTURES("structures");

    private final String id;

    RouteMode(String id) {
        this.id = id;
    }

    public String id() {
        return id;
    }

    public RouteMode next() {
        RouteMode[] vals = values();
        return vals[(ordinal() + 1) % vals.length];
    }

    public static RouteMode byId(String raw) {
        if (raw != null) {
            for (RouteMode mode : values()) {
                if (mode.id.equalsIgnoreCase(raw.trim())) {
                    return mode;
                }
            }
        }
        return SPIRAL;
    }
}
