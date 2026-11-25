package com.chunkvault.autopilot;

public enum StructureTargetType {
    END_SHIPS("end_ships"),
    END_CITIES("end_cities");

    private final String id;

    StructureTargetType(String id) {
        this.id = id;
    }

    public String id() {
        return id;
    }

    public StructureTargetType next() {
        StructureTargetType[] all = values();
        return all[(ordinal() + 1) % all.length];
    }

    public static StructureTargetType byId(String id) {
        if (id != null) {
            for (StructureTargetType t : values()) {
                if (t.id.equals(id)) {
                    return t;
                }
            }
        }
        return END_SHIPS;
    }
}
