package main;

import arc.Core;
import arc.util.Time;
import arc.util.Timer;
import arc.Events;
import mindustry.game.EventType;
import mindustry.game.Team;
import mindustry.gen.Groups;
import mindustry.gen.Player;
import mindustry.ui.builder.UiBuilder;

import static main.Localisation.local;
import static mindustry.ui.builder.UiBuilder.*;

public class Restart {

    private static final int VOTE_TIME = 300;
    private static boolean voting = false;
    private static long endsAt;
    private static Timer.Task voteTask;
    private static BuilderMenu menu;

    public static void init() {
        menu = new BuilderMenu(true, false, (player, action, result) -> {
            if ("yes".equals(action)) addVote(player);
        });
        Events.on(EventType.PlayerLeave.class, event -> {
            menu.forget(event.player);
            if (!voting) return;
            Cache.restartVotes.remove(event.player.uuid());
            // PlayerLeave fires before Groups.player removes the player.
            Core.app.post(Restart::refresh);
        });
        Events.on(EventType.PlayerJoin.class, event -> refresh());
    }

    private static void refresh() {
        if (!voting) return;
        if (Groups.player.isEmpty()) {
            reset();
        } else if (Cache.restartVotes.size >= votesNeeded()) {
            doRestart();
        } else {
            Groups.player.each(menu::isOpen, p -> menu.update(p, "count", table().add(countLabel(p))));
        }
    }

    private static void startVote(Player player) {
        voting = true;
        Cache.restartVotes.clear();
        Cache.restartVotes.add(player.uuid());
        endsAt = Time.millis() + VOTE_TIME * 1000L;
        Groups.player.each(p -> {
            p.sendMessage(local(p, "uiRestartStarted", player.name));
            if (p != player) show(p, player);
        });
        voteTask = Timer.schedule(() -> {
            if (voting) {
                voting = false;
                menu.hideAll();
                Cache.restartVotes.clear();
                Groups.player.each(p -> p.sendMessage(local(p, "uiRestartFailed")));
            }
        }, VOTE_TIME);
    }

    private static void show(Player p, Player initiator) {
        menu.show(p, local(p, "uiRestartTitle"), table()
                .add(label(local(p, "uiRestartMessage", initiator.name)).wrap().labelAlign("center").width(Ui.WIDTH).padBottom(6f)).row()
                .add(table().id("count").add(countLabel(p)).padBottom(8f)).row()
                .add(button(local(p, "uiBtnVoteYes")).icon("ok").clicked("yes").width(Ui.WIDTH).height(48f)));
    }

    private static LabelBuilder countLabel(Player p) {
        return label("[lightgray]" + local(p, "uiRestartCount", Cache.restartVotes.size, votesNeeded())).labelAlign("center").width(Ui.WIDTH);
    }

    private static int votesNeeded() {
        return votesNeeded(Groups.player.size());
    }

    static int votesNeeded(int players) {
        return Math.max(1, (players * 3 + 4) / 5);
    }

    public static void addVote(Player player) {
        if (Resources.roundEnding) return;
        if (Groups.player.size() == 1) {
            doRestart();
            return;
        }
        if (!voting) {
            startVote(player);
            return;
        }
        if (Cache.restartVotes.contains(player.uuid())) {
            player.sendMessage(local(player, "restartVoteAgain"));
            return;
        }
        Cache.restartVotes.add(player.uuid());
        int votesNeeded = votesNeeded();
        int currentVotes = Cache.restartVotes.size;
        Groups.player.each(p -> p.sendMessage(local(p, "uiRestartVoted", player.name, currentVotes, votesNeeded)));
        // voted with /restart while the window was open
        menu.hide(player);
        refresh();
    }

    public static String hudLine(Player p) {
        if (!voting) return null;
        int seconds = Math.max(0, (int) Math.ceil((endsAt - Time.millis()) / 1000f));
        return local(p, "hudVoteRestart", Cache.restartVotes.size, votesNeeded(), seconds / 60, seconds % 60);
    }

    public static void doRestart() {
        if (Resources.roundEnding) return;
        endRound();
        MapVote.start();
    }

    public static void endRound() {
        if (Resources.roundEnding) return;
        Resources.roundEnding = true;
        Groups.player.each(p -> {
            p.clearUnit();
            p.team(Team.derelict);
        });
        Resources.maxTime = 0;
        reset();
        PayloadVote.cancel();
        MenuManager.reset();
        Cache.teamRequests.clear();
        Cache.playerTeams.clear();
    }

    public static void reset() {
        if (voting) menu.hideAll();
        voting = false;
        if (voteTask != null) voteTask.cancel();
        voteTask = null;
        Cache.restartVotes.clear();
    }

}
