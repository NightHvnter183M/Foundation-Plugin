package main;

import arc.Events;
import arc.struct.ObjectMap;
import arc.util.Time;
import mindustry.content.Blocks;
import mindustry.game.EventType;
import mindustry.game.Team;
import mindustry.gen.Groups;
import mindustry.gen.Iconc;
import mindustry.world.blocks.storage.CoreBlock;

import static main.Localisation.local;
import static mindustry.Vars.state;

public class TeamDestroyTracker {

    private static final float KILL_CREDIT_TIME = 60f * 30f;
    private static final ObjectMap<Team, LastHit> lastHits = new ObjectMap<>();

    private static final class LastHit {
        Team attacker;
        TeamInfo attackerInfo;
        float time;
    }

    public static void init() {

        Events.on(EventType.ResetEvent.class, e -> lastHits.clear());

        Events.on(EventType.BuildDamageEvent.class, event -> {
            if (!(event.build instanceof CoreBlock.CoreBuild) || event.source == null) return;

            Team attacker = event.source.team;
            Team victim = event.build.team;
            if (Resources.roundEnding || !Cache.teamsInfo.containsKey(victim) || attacker == victim) return;
            if (attacker != state.rules.waveTeam && !Cache.teamsInfo.containsKey(attacker)) return;

            LastHit hit = lastHits.get(victim);
            if (hit == null) {
                hit = new LastHit();
                lastHits.put(victim, hit);
            }
            hit.attacker = attacker;
            hit.attackerInfo = Cache.teamsInfo.get(attacker);
            hit.time = Time.time;
        });

        Events.on(EventType.CoreChangeEvent.class, event -> {
            if (event.core == null) return;

            Team victimTeam = event.core.team;
            TeamInfo info = Cache.teamsInfo.get(victimTeam);
            if (Resources.roundEnding || !TeamInfo.isPlayerTeam(victimTeam) || info == null) return;

            // Wait for core upgrades to finish. A reset or another incarnation invalidates the check.
            Time.run(1f, () -> {
                if (!Resources.roundEnding && Cache.teamsInfo.get(victimTeam) == info) checkElimination(victimTeam);
            });
        });
    }

    public static boolean hasMainCore(Team team) {
        return team.cores().contains(c -> c.block == Blocks.coreNucleus || c.block == Blocks.coreFoundation);
    }

    private static void checkElimination(Team victimTeam) {
        if (hasMainCore(victimTeam)) return;

        Team destroyer = findDestroyer(victimTeam);
        if (destroyer == null) {
            TeamInfo info = Cache.teamsInfo.get(victimTeam);
            destroyer = PointsManager.surrenderCredit(victimTeam, info == null ? 0f : info.getRating());
        }
        announceDestroyed(victimTeam, destroyer);
        if (destroyer != null) {
            int points = PointsManager.pointCounter(destroyer, victimTeam);
            BattleLog.onDestroyed(victimTeam, destroyer, points);
        }
        killTeam(victimTeam);
    }

    private static Team findDestroyer(Team victimTeam) {
        LastHit hit = lastHits.remove(victimTeam);
        if (hit == null || Time.time - hit.time > KILL_CREDIT_TIME) return null;
        if (hit.attacker != state.rules.waveTeam && Cache.teamsInfo.get(hit.attacker) != hit.attackerInfo) return null;
        return hit.attacker;
    }

    private static void killTeam(Team team) {
        // Release the id before destroying the remaining shards, which also fire CoreChangeEvent.
        TeamInfo info = Cache.teamsInfo.remove(team);
        lastHits.remove(team);
        BattleLog.forgetTeam(team);
        for (var entry : Cache.teamsInfo) entry.value.forgetAttacker(team);

        team.data().destroyToDerelict();

        Groups.player.each(p -> p.team() == team, p -> {
            p.team(Team.derelict);
            if (p.unit() != null) {
                p.unit().kill();
            }
        });

        if (info != null) MenuManager.removeRequests(info.getLeaderUuid());
        for (var it = Cache.playerTeams.entries(); it.hasNext(); ) {
            if (it.next().value == team) it.remove();
        }
        MenuManager.refreshTeamPanels();
    }

    public static void surrenderTeam(Team team) {

        if (Resources.roundEnding || !TeamInfo.isPlayerTeam(team) || !Cache.teamsInfo.containsKey(team)) return;

        Team winner = PointsManager.surrenderCredit(team, PointsManager.rating(team));
        announceSurrender(team, winner);
        if (winner != null) {
            PointsManager.pointCounter(winner, team);
        }
        killTeam(team);
    }

    private static void announceDestroyed(Team victim, Team destroyer) {
        if (!TeamInfo.isPlayerTeam(victim)) return;

        String victimName = Ui.teamTitle(victim), victimLife = Ui.duration(lifetime(victim));
        boolean byTeam = TeamInfo.isPlayerTeam(destroyer);
        String destroyerName = byTeam ? Ui.teamTitle(destroyer) : null;
        String destroyerLife = byTeam ? Ui.duration(lifetime(destroyer)) : null;
        boolean byWaves = destroyer != null && destroyer == state.rules.waveTeam;

        Groups.player.each(p -> {
            String text = byTeam ? local(p, "uiTeamDestroyedBy", destroyerName, victimName, victimLife, destroyerLife)
                    : byWaves ? local(p, "uiTeamDestroyedByWaves", victimName, victimLife)
                      : local(p, "uiTeamDestroyed", victimName, victimLife);
            p.sendMessage("[scarlet]" + Iconc.modePvp + "[] " + text);
        });
    }

    private static void announceSurrender(Team team, Team winner) {
        if (!TeamInfo.isPlayerTeam(team)) return;
        String name = Ui.teamTitle(team), life = Ui.duration(lifetime(team));
        if (winner == null) {
            Groups.player.each(p -> p.sendMessage("[lightgray]" + Iconc.modePvp + "[] " + local(p, "uiTeamSurrendered", name, life)));
            return;
        }
        String winnerName = Ui.teamTitle(winner), winnerLife = Ui.duration(lifetime(winner));
        Groups.player.each(p -> p.sendMessage("[scarlet]" + Iconc.modePvp + "[] " + local(p, "uiTeamSurrenderedTo", winnerName, name, life, winnerLife)));
    }

    private static int lifetime(Team team) {
        TeamInfo info = Cache.teamsInfo.get(team);
        return info == null ? 0 : info.lifetimeSeconds();
    }
}