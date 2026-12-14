package com.heonezen.raytrace.config;

import com.heonezen.raytrace.util.EntityKind;
import org.bukkit.Material;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

public final class WorldSettings {

    private final boolean enabled;
    private final List<LayerBand> layers;
    private final int maskCeilingY;
    private final boolean hideMobs;
    private final boolean hidePlayers;
    private final boolean hideVehicles;
    private final boolean hideDecorations;
    private final boolean hideItems;
    private final boolean hideProjectiles;
    private final boolean hideMisc;
    private final int surfaceBuffer;
    private final int[] bandTops;
    private final Material[] bandBlocks;

    public WorldSettings(boolean enabled, List<LayerBand> rawLayers, boolean hideMobs, boolean hidePlayers, int surfaceBuffer) {
        this(enabled, rawLayers, hideMobs, hidePlayers, true, true, true, true, true, surfaceBuffer);
    }

    public WorldSettings(boolean enabled, List<LayerBand> rawLayers, boolean hideMobs, boolean hidePlayers, boolean hideVehicles, boolean hideDecorations, boolean hideItems, int surfaceBuffer) {
        this(enabled, rawLayers, hideMobs, hidePlayers, hideVehicles, hideDecorations, hideItems, true, true, surfaceBuffer);
    }

    public WorldSettings(boolean enabled, List<LayerBand> rawLayers, boolean hideMobs, boolean hidePlayers, boolean hideVehicles, boolean hideDecorations, boolean hideItems, boolean hideProjectiles, boolean hideMisc, int surfaceBuffer) {
        this.enabled = enabled;
        this.hideMobs = hideMobs;
        this.hidePlayers = hidePlayers;
        this.hideVehicles = hideVehicles;
        this.hideDecorations = hideDecorations;
        this.hideItems = hideItems;
        this.hideProjectiles = hideProjectiles;
        this.hideMisc = hideMisc;
        this.surfaceBuffer = surfaceBuffer;

        List<LayerBand> sorted = new ArrayList<>(rawLayers);
        sorted.sort(Comparator.comparingInt(LayerBand::belowY).reversed());
        this.layers = List.copyOf(sorted);
        this.maskCeilingY = sorted.isEmpty() ? Integer.MIN_VALUE : sorted.get(0).belowY();
        this.bandTops = new int[sorted.size()];
        this.bandBlocks = new Material[sorted.size()];
        for (int i = 0; i < sorted.size(); i++) {
            bandTops[i] = sorted.get(i).belowY();
            bandBlocks[i] = sorted.get(i).block();
        }
    }

    public boolean sameTerrainMask(WorldSettings other) {
        if (other == null || terrainMaskingEnabled() != other.terrainMaskingEnabled()) {
            return false;
        }
        return !terrainMaskingEnabled() || (surfaceBuffer == other.surfaceBuffer && layers.equals(other.layers));
    }

    public boolean enabled() {
        return enabled;
    }

    public boolean terrainMaskingEnabled() {
        return enabled && !layers.isEmpty();
    }

    public boolean hideMobs() {
        return enabled && hideMobs;
    }

    public boolean hidePlayers() {
        return enabled && hidePlayers;
    }

    public boolean hideVehicles() {
        return enabled && hideVehicles;
    }

    public boolean hideDecorations() {
        return enabled && hideDecorations;
    }

    public boolean hideItems() {
        return enabled && hideItems;
    }

    public boolean hideProjectiles() {
        return enabled && hideProjectiles;
    }

    public boolean hideMisc() {
        return enabled && hideMisc;
    }

    public boolean hides(EntityKind kind) {
        return switch (kind) {
            case PLAYER -> hidePlayers();
            case MOB -> hideMobs();
            case VEHICLE -> hideVehicles();
            case DECOR -> hideDecorations();
            case ITEM -> hideItems();
            case PROJECTILE -> hideProjectiles();
            case MISC -> hideMisc();
            case OTHER -> false;
        };
    }

    public boolean hidesAnyEntity() {
        return hideMobs() || hidePlayers() || hideVehicles() || hideDecorations() || hideItems() || hideProjectiles() || hideMisc();
    }

    public int maskCeilingY() {
        return maskCeilingY;
    }

    public int surfaceBuffer() {
        return surfaceBuffer;
    }

    public boolean isMaskedY(int y, int worldMinY) {
        return terrainMaskingEnabled() && y >= worldMinY && y < maskCeilingY;
    }

    // The fake block at this Y, or null for a world without layers.
    public Material fakeBlockFor(int y) {
        int[] tops = bandTops;
        Material[] blocks = bandBlocks;
        if (blocks.length == 0) {
            return null;
        }
        Material result = blocks[blocks.length - 1];
        for (int i = 0; i < tops.length; i++) {
            if (y < tops[i]) {
                result = blocks[i];
            } else {
                break;
            }
        }
        return result;
    }
}
