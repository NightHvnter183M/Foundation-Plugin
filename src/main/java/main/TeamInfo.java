package main;

import arc.struct.ObjectFloatMap;
import arc.util.Strings;
import mindustry.game.Team;
import mindustry.gen.Player;

import static mindustry.Vars.state;

public class TeamInfo {

    public static final int FIRST_PLAYER_TEAM_ID = 7;

    private String leaderUuid;
    private String leaderName;
    private final double createdTick;
    private float rating;
    private float maxRating;
    private final ObjectFloatMap<Team> losses = new ObjectFloatMap<>();

    public TeamInfo(Player leader) {
        this(leader.uuid(), leader.name, state.tick);
    }

    TeamInfo(String uuid, String name, double tick) {
        leaderUuid = uuid;
        leaderName = Strings.stripColors(name);
        createdTick = tick;
    }

    public static boolean isPlayerTeam(Team team) {
        return team != null && team.id >= FIRST_PLAYER_TEAM_ID;
    }

    public String getLeaderUuid() {
        return leaderUuid;
    }

    public void clearLeader() {
        leaderUuid = null;
        leaderName = null;
    }

    public void setLeader(Player leader) {
        leaderUuid = leader.uuid();
        leaderName = Strings.stripColors(leader.name);
    }

    public String getLeaderName() {
        return leaderName;
    }

    public boolean isLeader(Player player) {
        return player != null && player.uuid().equals(leaderUuid);
    }

    public int lifetimeSeconds() {
        return (int) Math.max(0, (state.tick - createdTick) / 60.0);
    }

    public float getRating() {
        return rating;
    }

    public void setRating(float rating) {
        this.rating = rating;
        if (rating > maxRating) {
            maxRating = rating;
            losses.clear();
        }
    }

    public float getMaxRating() {
        return maxRating;
    }

    public void addLoss(Team attacker, float points) {
        losses.increment(attacker, 0f, points);
    }

    public void forgetAttacker(Team attacker) {
        losses.remove(attacker, 0f);
    }

    public Team mainAttacker() {
        Team best = null;
        float most = 0f;
        for (ObjectFloatMap.Entry<Team> entry : losses) {
            if (entry.value > most) {
                most = entry.value;
                best = entry.key;
            }
        }
        return best;
    }
}