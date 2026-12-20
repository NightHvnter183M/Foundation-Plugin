package main;

import arc.Events;
import arc.struct.ObjectIntMap;
import arc.struct.Seq;
import mindustry.content.Blocks;
import mindustry.content.UnitTypes;
import mindustry.game.EventType;
import mindustry.game.Team;
import mindustry.gen.Groups;
import mindustry.gen.Payloadc;
import mindustry.gen.Unit;
import mindustry.type.UnitType;
import mindustry.world.Block;
import mindustry.world.blocks.payloads.Payload;
import mindustry.world.blocks.payloads.UnitPayload;
import mindustry.world.blocks.storage.CoreBlock;

public class PointsManager {

    public static final float SURRENDER_SHARE = 0.5f;

    private static final ObjectIntMap<UnitType> unitScores = new ObjectIntMap<>();
    public static void init() {
        // t1 - 1 point
        for (var u : new UnitType[]{UnitTypes.dagger, UnitTypes.nova, UnitTypes.crawler, UnitTypes.stell, UnitTypes.merui, UnitTypes.elude, UnitTypes.flare, UnitTypes.risso, UnitTypes.retusa}) {
            unitScores.put(u, 1);
        }
        // t2 - 2 points
        for (var u : new UnitType[]{UnitTypes.mace, UnitTypes.pulsar, UnitTypes.atrax, UnitTypes.locus, UnitTypes.cleroi, UnitTypes.horizon, UnitTypes.avert, UnitTypes.minke, UnitTypes.oxynoe}) {
            unitScores.put(u, 2);
        }
        // t3 - 4 points
        for (var u : new UnitType[]{UnitTypes.fortress, UnitTypes.quasar, UnitTypes.spiroct, UnitTypes.precept, UnitTypes.anthicus, UnitTypes.zenith, UnitTypes.mega, UnitTypes.obviate, UnitTypes.bryde, UnitTypes.cyerce}) {
            unitScores.put(u, 4);
        }
        // t4 - 8 points
        for (var u : new UnitType[]{UnitTypes.scepter, UnitTypes.vela, UnitTypes.arkyid, UnitTypes.vanquish, UnitTypes.tecta, UnitTypes.antumbra, UnitTypes.quad, UnitTypes.quell, UnitTypes.sei, UnitTypes.aegires}) {
            unitScores.put(u, 8);
        }
        // t5 - 16 points
        for (var u : new UnitType[]{UnitTypes.reign, UnitTypes.corvus, UnitTypes.toxopid, UnitTypes.conquer, UnitTypes.collaris, UnitTypes.eclipse, UnitTypes.oct, UnitTypes.disrupt, UnitTypes.omura, UnitTypes.navanax}) {
            unitScores.put(u, 16);
        }

        // Sample once per simulation tick, including short-lived teams.
        Events.run(EventType.Trigger.beforeGameUpdate, () -> {
            if (!Resources.roundEnding) updateRatings();
        });

        // Who takes rating away from a team (its units and cores): decides who gets the credit if it gives up
        Events.on(EventType.UnitBulletDestroyEvent.class, event -> {
            if (event.unit != null && event.bullet != null) addLoss(event.unit.team, event.bullet.team, unitPoints(event.unit));
        });
        Events.on(EventType.BuildingBulletDestroyEvent.class, event -> {
            if (event.build instanceof CoreBlock.CoreBuild && event.bullet != null) {
                addLoss(event.build.team, event.bullet.team, corePoints(event.build.block));
            }
        });
    }

    private static void addLoss(Team victim, Team attacker, float points) {
        if (Resources.roundEnding || victim == attacker || points <= 0f || !Cache.teamsInfo.containsKey(attacker)) return;
        TeamInfo info = Cache.teamsInfo.get(victim);
        if (info != null) info.addLoss(attacker, points);
    }

    public static void updateRatings() {
        for (var entry : Cache.teamsInfo) {
            if (TeamDestroyTracker.hasMainCore(entry.key)) {
                entry.value.setRating(calculateTeamRating(entry.key));
            }
        }
    }

    public static float rating(Team team) {
        return calculateTeamRating(team);
    }

    public static Team surrenderCredit(Team team, float rating) {
        TeamInfo info = Cache.teamsInfo.get(team);
        if (info == null || rating >= info.getMaxRating() * SURRENDER_SHARE) return null;
        Team attacker = info.mainAttacker();
        return attacker != team && TeamInfo.isPlayerTeam(attacker) && TeamDestroyTracker.hasMainCore(attacker) ? attacker : null;
    }

    /** Gives the destroyer's players their points; returns the points each one got (0 if none). */
    public static int pointCounter(Team teamDestroyer, Team teamVictim) {
        if (teamDestroyer == null || teamDestroyer == teamVictim) return 0;
        if (!Cache.teamsInfo.containsKey(teamDestroyer) || !TeamDestroyTracker.hasMainCore(teamDestroyer)) return 0;

        float pointsDestroyer = calculateTeamRating(teamDestroyer);
        // A team is worth the best rating it has had, not what is left of it at the end
        float pointsVictim = calculateTeamRating(teamVictim);
        TeamInfo victimInfo = Cache.teamsInfo.get(teamVictim);
        if (victimInfo != null) {
            pointsVictim = Math.max(pointsVictim, victimInfo.getMaxRating());
        }

        int players = Groups.player.count(p -> p.team() == teamDestroyer);
        if (players == 0) return 0;
        int finalPoints = reward(pointsVictim, pointsDestroyer, players);

        Seq<LeaderBoardManager.PointsEntry> entries = new Seq<>();
        Groups.player.each(p -> p.team() == teamDestroyer, p ->
                entries.add(new LeaderBoardManager.PointsEntry(p.uuid(), p.name(), finalPoints)));
        LeaderBoardManager.addPoints(entries, () -> {
            for (var entry : entries) {
                var player = Groups.player.find(p -> entry.uuid().equals(p.uuid()));
                if (player != null) player.sendMessage(Localisation.local(player, "teamEliminationMessage") + " " + entry.points());
            }
        });
        return finalPoints;
    }

    /** A team's current strength: cores and units, the same score the points use. */
    public static float teamRating(Team team) {
        return calculateTeamRating(team);
    }

    static int reward(float victim, float destroyer, int players) {
        return Math.max(1, Math.round(victim / Math.max(1f, destroyer) * 100f / players));
    }

    private static float calculateTeamRating(Team team) {
        float points = 0f;
        //Calculating core's points
        for (var core : team.cores()) {
            points += corePoints(core.block);
        }
        // Mindustry already counts units by type, including units inside payloads.
        var data = team.data();
        for (var entry : unitScores) {
            points += data.countType(entry.key) * entry.value;
        }
        return points;
    }

    private static float corePoints(Block core) {
        if (core == Blocks.coreNucleus) return 10f;
        if (core == Blocks.coreFoundation) return 5f;
        if (core == Blocks.coreShard) return 1f;
        return 0f;
    }

    private static float unitPoints(Unit unit) {
        float points = unitScores.get(unit.type, 0);
        if (unit instanceof Payloadc carrier) {
            for (Payload payload : carrier.payloads()) {
                if (payload instanceof UnitPayload carried) points += unitPoints(carried.unit);
            }
        }
        return points;
    }
}