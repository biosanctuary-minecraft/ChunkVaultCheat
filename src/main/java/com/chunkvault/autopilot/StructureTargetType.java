package com.chunkvault.autopilot;

public enum StructureTargetType {
    END_SHIPS("end_ships"),
    END_CITIES("end_cities"),
    STRONGHOLDS("strongholds"),
    VILLAGES("villages"),
    TRIAL_CHAMBERS("trial_chambers");

    private final String id;

    StructureTargetType(String id) {
        this.id = id;
    }

    public String id() {
        return id;
    }

    public boolean isOverworld() {
        return this == STRONGHOLDS || this == VILLAGES || this == TRIAL_CHAMBERS;
    }

    public String requiredDimension() {
        return isOverworld() ? "minecraft:overworld" : "minecraft:the_end";
    }

    public String hudEtaKey() {
        return switch (this) {
            case END_SHIPS -> "hud.structures_eta";
            case END_CITIES -> "hud.structures_eta_cities";
            case STRONGHOLDS -> "hud.structures_eta_strongholds";
            case VILLAGES -> "hud.structures_eta_villages";
            case TRIAL_CHAMBERS -> "hud.structures_eta_trial_chambers";
        };
    }

    public String tooltipKey(boolean hasShip) {
        return switch (this) {
            case STRONGHOLDS -> "autopilot.struct.tip.stronghold";
            case VILLAGES -> "autopilot.struct.tip.village";
            case TRIAL_CHAMBERS -> "autopilot.struct.tip.trial_chamber";
            case END_SHIPS, END_CITIES -> hasShip ? "autopilot.struct.tip.ship" : "autopilot.struct.tip.city";
        };
    }

    public StructureTargetType next() {
        StructureTargetType[] all = values();
        return all[(ordinal() + 1) % all.length];
    }

    public static StructureTargetType byId(String id) {
        if (id != null) {
            for (StructureTargetType t : values()) {
                if (t.id.equalsIgnoreCase(id)) {
                    return t;
                }
            }
        }
        return END_SHIPS;
    }
}
