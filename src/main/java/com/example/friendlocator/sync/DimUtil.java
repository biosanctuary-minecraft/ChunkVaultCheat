package com.example.friendlocator.sync;

import net.minecraft.world.phys.Vec3;

/** Измерения и пересчёт координат обычный мир <-> нижний мир. */
public final class DimUtil {

    public static final String OVER = "minecraft:overworld";
    public static final String NETHER = "minecraft:the_nether";
    public static final String END = "minecraft:the_end";

    private DimUtil() {}

    /** Точка из измерения from в координатах измерения to; null, если пересчитать нельзя (энд и др.). */
    public static Vec3 convert(Vec3 p, String from, String to) {
        if (from.equals(to)) return p;
        if (from.equals(OVER) && to.equals(NETHER)) return new Vec3(p.x / 8.0, p.y, p.z / 8.0);
        if (from.equals(NETHER) && to.equals(OVER)) return new Vec3(p.x * 8.0, p.y, p.z * 8.0);
        return null;
    }

    public static String shortName(String dim) {
        return switch (dim) {
            case OVER -> "Овер";
            case NETHER -> "Незер";
            case END -> "Энд";
            default -> dim.replace("minecraft:", "");
        };
    }
}
