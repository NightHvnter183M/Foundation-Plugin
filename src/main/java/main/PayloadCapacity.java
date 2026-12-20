package main;

import arc.Events;
import arc.util.Log;
import mindustry.game.EventType;
import mindustry.gen.Payloadc;
import mindustry.mod.data.PatchAsset;
import mindustry.type.UnitType;

import static mindustry.Vars.content;

public class PayloadCapacity {

    public static final float MULTIPLIER = 1.5f;
    private static final String PATCH_PATH = "foundation-payload-capacity.json";

    private static String patch;

    public static void init() {
        StringBuilder units = new StringBuilder();
        for (UnitType type : content.units()) {
            if (!(type.sample instanceof Payloadc) || type.payloadCapacity <= 0f) continue;
            if (units.length() > 0) units.append(',');
            float capacity = switch (type.name) {
                case "oct" -> 3600f;
                case "quell" -> 1296f;
                case "disrupt" -> 4096f;
                case "evoke" -> 0f;
                default -> type.payloadCapacity * MULTIPLIER;
            };
            units.append('"').append(type.name).append("\":{\"payloadCapacity\":").append(capacity).append('}');
        }
        patch = "{\"name\":\"Foundation PvP: payload x" + MULTIPLIER + "\",\"unit\":{" + units + "}}";
        Log.info("[Foundation] Payload capacity patch: @", patch);

        // Fired while a map (or a save) is loading, with the patches that are about to be applied
        Events.on(EventType.DataPatchLoadEvent.class, event -> {
            event.assets.removeAll(asset -> PATCH_PATH.equals(asset.path));
            PatchAsset asset = new PatchAsset(patch);
            asset.setPath(PATCH_PATH);
            event.assets.add(asset);
        });
    }
}
