package main;

import arc.Core;
import arc.math.Mathf;
import arc.struct.Seq;
import arc.util.Strings;
import mindustry.content.Items;
import mindustry.core.GameState;
import mindustry.game.Teams;
import mindustry.mod.Plugin;
import mindustry.net.Administration;
import mindustry.game.EventType;
import arc.Events;
import arc.util.CommandHandler;
import arc.util.Log;
import arc.util.Time;
import mindustry.content.Blocks;
import mindustry.content.Planets;
import mindustry.game.Team;
import mindustry.gen.Call;
import mindustry.gen.Groups;
import mindustry.gen.Player;
import mindustry.type.ItemStack;
import mindustry.world.Tile;
import mindustry.world.blocks.storage.CoreBlock;

import java.util.HashSet;
import java.util.Set;

import static main.Cache.teamRequests;
import static main.Resources.*;
import static mindustry.Vars.*;

public class Main extends Plugin {

    private boolean isPause = false;
    private static final Team DEFAULT_TEAM = Team.derelict;
    private static final float MIN_CORE_DISTANCE = 150f;
    private final Seq<HelpEntry> helpEntries = new Seq<>();
    private String lastMotd;

    @Override
    public void init() {
        Administration.Config.serverName.set("[#5F9EA0]Foundation PvP");
        Administration.Config.motd.set("");

        MapVote.init();
        PayloadVote.init();
        Restart.init();
        MenuManager.init();
        TeamDestroyTracker.init();
        PointsManager.init();
        PayloadWeapons.init();
        PayloadCapacity.init();
        LeaderBoardManager.init();
        BattleLog.init();
        Blocks.coreShard.unitCapModifier = 1;
        Blocks.coreFoundation.unitCapModifier = 2;
        Blocks.coreNucleus.unitCapModifier = 4;

        // A joining player gets a team here, before the world is sent to them:
        // their own team if it is still alive, otherwise spectators.
        // (The vanilla PvP assigner would first put them into the team with the fewest players.)
        netServer.assigner = (player, players) -> {
            Team saved = Cache.playerTeams.get(player.uuid());
            return !roundEnding && saved != null && Cache.teamsInfo.containsKey(saved) && saved.active() ? saved : DEFAULT_TEAM;
        };

        // All of this belongs to one round: team ids are reused on the next map
        Events.on(EventType.ResetEvent.class, event -> {
            roundEnding = false;
            Cache.teamsInfo.clear();
            Cache.teamRequests.clear();
            Cache.playerTeams.clear();
            MenuManager.reset();
            MapVote.reset();
            Restart.reset();
        });

        // setting up a timer to restart the game after maxTime seconds
        Time.runTask(0, new Runnable() {
            @Override
            public void run() {
                Time.runTask(60f, this);
                if (!state.isGame()) return;
                // the panel under the minimap
                Hud.update();
                if (roundEnding || state.isPaused()) return;
                updateMOTD();
                if (maxTime > 0) {
                    maxTime--;
                } else if (maxTime == 0) {
                    Restart.doRestart();
                }
            }
        });

        Events.on(EventType.GameOverEvent.class, event -> Restart.endRound());

        // When a player joins the server (their team was already chosen by netServer.assigner)
        Events.on(EventType.PlayerJoin.class, event -> {
            Player pl = event.player;
            if (!roundEnding) {
                MenuManager.claimLeadership(pl);
                MenuManager.showGuide(pl);
            }
            // they may be back in their team: its members changed
            MenuManager.refreshTeamPanels();
            //unpausing server if it was paused
            if (isPause || state.isPaused()) {
                state.set(GameState.State.playing);
                isPause = false;
                Log.info("Server's been unpaused");
            }
        });
        // When a player leaves the server
        Events.on(EventType.PlayerLeave.class, event -> {
            Player pl = event.player;
            Team team = pl.team();
            // Remember the team only while it is alive: later its id can be given to a new team
            if (!roundEnding && Cache.teamsInfo.containsKey(team) && team.active()) {
                Cache.playerTeams.put(pl.uuid(), team);
            } else {
                Cache.playerTeams.remove(pl.uuid());
            }
            teamRequests.remove(pl.uuid());
            MenuManager.forget(pl);
            // The leader left: an online teammate takes over (if nobody is online, the leader keeps the role)
            TeamInfo info = Cache.teamsInfo.get(team);
            if (info != null && info.isLeader(pl)) {
                MenuManager.passLeadership(team, pl);
            }
            // the player is removed after this event: refresh the panels once they are gone
            Core.app.post(MenuManager::refreshTeamPanels);
            //pausing server
            if (Groups.player.size() == 1) {
                state.set(GameState.State.paused);
                isPause = true;
                Log.info("Server is paused");
            }
        });

        Events.on(EventType.UnitSpawnEvent.class, event -> {
            if (event.unit != null && event.unit.team == Team.crux) {
                event.unit.controller(new DynamicCruxAi.CruxController());
            }
        });

        // When a player clicks on a tile to create a core and command
        Events.on(EventType.TapEvent.class, event -> {
            Player player = event.player;
            Tile tile = event.tile;
            if (roundEnding || tile == null || player.team() != DEFAULT_TEAM) return;
            if (!isValidSpawn(tile, MIN_CORE_DISTANCE)) {
                player.sendMessage(Localisation.local(player, "tooCloseCoreWarning"));
                return;
            }
            if (nearWaveSpawn(tile)) {
                player.sendMessage(Localisation.local(player, "tooCloseSpawnWarning"));
                return;
            }

            // creating a new team
            Team newTeam = takeNewTeam();
            if (newTeam == null) {
                player.sendMessage(Localisation.local(player, "noFreeTeams"));
                return;
            }
            // Always a fresh TeamInfo: this id may have belonged to an eliminated team
            TeamInfo info = new TeamInfo(player);
            Cache.teamsInfo.put(newTeam, info);
            teamRequests.remove(player.uuid());
            tile.setNet(Blocks.coreNucleus, newTeam, 0);
            info.setRating(PointsManager.rating(newTeam));
            Time.run(1f, () -> {
                if (!roundEnding && Cache.teamsInfo.get(newTeam) == info) giveStartingResources(newTeam);
            });
            player.team(newTeam);
            MenuManager.refreshTeamPanels();
        });
        // Replace a vault with a shard only if there is still room for it next tick.
        Events.on(EventType.BlockBuildEndEvent.class, event -> {
            if (roundEnding || event.breaking || event.tile == null || event.tile.block() != Blocks.vault) return;
            Team builderTeam = event.team;
            Tile tile = event.tile;

            TeamInfo info = Cache.teamsInfo.get(builderTeam);
            var vault = tile.build;
            if (info == null || nearEnemyCore(tile, MIN_CORE_DISTANCE, builderTeam)) return;

            Time.run(1f, () -> {
                // During this tick the vault may have been removed or the team eliminated
                if (roundEnding || tile.build != vault || tile.block() != Blocks.vault || tile.team() != builderTeam) return;
                if (Cache.teamsInfo.get(builderTeam) != info || !TeamDestroyTracker.hasMainCore(builderTeam)) return;
                if (nearEnemyCore(tile, MIN_CORE_DISTANCE, builderTeam)) return;
                tile.setNet(Blocks.coreShard, builderTeam, 0);
            });
        });
        Events.on(EventType.PlayEvent.class, event -> {
            roundEnding = false;
            maxTime = 10800;
            state.rules.pvp = true;
            state.rules.pvpAutoPause = false;
            state.rules.canGameOver = false;
            state.rules.waveTeam = Team.crux;
            state.rules.randomWaveAI = true;
            state.rules.unitCap = 8;
            state.rules.planet = Planets.sun;
            state.rules.defaultTeam = Team.all[0];
            state.rules.unitCostMultiplier = 0.75f;
            state.rules.unitDamageMultiplier = 1.414f;
            state.rules.unitBuildSpeedMultiplier = 0.334f;
            // payload update: the default until this round's vote ends (PayloadVote)
            PayloadVote.roundStarted();
            state.rules.reactorExplosions = true;
            state.rules.logicUnitBuild = true;
            state.rules.polygonCoreProtection = false;
            // starting items are given to every new core in giveStartingResources()
            Call.setRules(state.rules);
            // Only remove cores that were already on the map when play started.
            Seq<CoreBlock.CoreBuild> mapCores = new Seq<>();
            Groups.build.each(b -> {
                if (b instanceof CoreBlock.CoreBuild core) mapCores.add(core);
            });
            Groups.player.each(p -> {
                p.clearUnit();
                p.team(DEFAULT_TEAM);
            });
            Time.run(2f, () -> {
                for (var core : mapCores) {
                    if (core.isValid() && world.tile(core.tile.pos()) == core.tile) core.tile.removeNet();
                }
            });
            if (isPause) {
                if (Groups.player.isEmpty()) {
                    state.set(GameState.State.paused);
                    Log.info("server is paused");
                } else {
                    state.set(GameState.State.playing);
                    isPause = false;
                    Log.info("server is unpaused");
                }
            }
        });
    }

    protected void updateMOTD() {
        int hours = maxTime / 3600;
        int minutes = (maxTime % 3600) / 60;
        String timeString = String.format("%02d:%02d", hours, minutes);
        String motd = custommotd + timeString;
        // Only hours:minutes are shown, so the text actually changes once a minute
        if (!motd.equals(lastMotd)) {
            Administration.Config.desc.set(motd);
            lastMotd = motd;
        }
    }

    private void giveStartingResources(Team team) {
        if (team.core() == null) return;
        // Built here, not in a static field: the plugin class is loaded before game content exists,
        // so Items.copper etc. would still be null in a static initializer
        ItemStack[] startItems = ItemStack.with(
                Items.copper, 600,
                Items.lead, 600,
                Items.metaglass, 100,
                Items.beryllium, 100
        );
        for (ItemStack stack : startItems) {
            team.core().items.set(stack.item, stack.amount);
        }
    }

    @Override
    public void registerClientCommands(CommandHandler handler) {
        CommandHandler.CommandRunner<Player> restartCom = (args, player) -> Restart.addVote(player);

        CommandHandler.CommandRunner<Player> destroyCom = (args, player) -> {
            if (roundEnding) return;
            Tile tile = player.tileOn();
            // Only a building of your own team (spectators can't destroy anything).
            // If it was the team's last nucleus/foundation, TeamDestroyTracker eliminates the team as usual.
            if (tile == null || tile.build == null || !TeamInfo.isPlayerTeam(player.team()) || tile.build.team != player.team()) return;
            tile.build.kill();
        };

        CommandHandler.CommandRunner<Player> spectateCom = (args, player) -> spectateCommand(player);

        // one panel for everything about teams: members, requests, joining another team, leaving
        CommandHandler.CommandRunner<Player> teamCom = (args, player) -> MenuManager.showTeamPanel(player);

        CommandHandler.CommandRunner<Player> topCom = (args, player) -> MenuManager.showLeaderBoard(player);

        CommandHandler.CommandRunner<Player> guideCom = (args, player) -> MenuManager.showGuide(player);

        CommandHandler.CommandRunner<Player> lobbyCom = (args, player) -> Call.connect(player.con, "c15.play2go.cloud", 20042);

        CommandHandler.CommandRunner<Player> rankCom = (args, player) -> LeaderBoardManager.getPlayerStats(player.uuid(), stats -> {
            if (!player.isAdded()) return; // left while the query was running
            if (stats == null) {
                player.sendMessage(Localisation.local(player, "leaderboardPositionNotFound"));
                return;
            }
            player.sendMessage(
                    Localisation.local(player, "StatisticsMessage") + "\n" +
                            Localisation.local(player, "StatisticsPosition") + " " + stats.position + "\n" +
                            Localisation.local(player, "StatisticsPoints") + " " + stats.points
            );
        });

        CommandHandler.CommandRunner<Player> payloadCom = (args, player) -> PayloadVote.command(player);

        CommandHandler.CommandRunner<Player> forceCom = (args, player) -> {
            if (!player.admin()) {
                player.sendMessage("[red]Access denied.");
                return;
            }
            Restart.doRestart();
        };

        CommandHandler.CommandRunner<Player> battleLogCom = (args, player) -> {
            if (!player.admin()) {
                player.sendMessage("[red]Access denied.");
                return;
            }
            BattleLogMenu.show(player);
        };

        CommandHandler.CommandRunner<Player> cTeamCom = (args, player) -> {
            if (!player.admin()) {
                player.sendMessage("[red]Access denied.");
                return;
            }
            int teamId = Strings.canParseInt(args[0]) ? Strings.parseInt(args[0]) : -1;
            if (teamId < 0 || teamId >= Team.all.length) {
                player.sendMessage("[red]Invalid team ID.");
                sendAvailableTeams(player);
                return;
            }
            Player target = player;
            if (args.length > 1) {
                String targetName = args[1].toLowerCase();
                target = Groups.player.find(p -> p.plainName().toLowerCase().equals(targetName));
                if (target == null) {
                    player.sendMessage("[red]Invalid player name.");
                    return;
                }
            }
            MenuManager.adminChangeTeam(target, Team.all[teamId]);
        };

        // No "t" and "a" aliases: those are the vanilla team and admin chat,
        // and the client's team chat mode sends its messages as "/t ..."
        helpEntries.clear();
        addCommand(handler, "Back to lobby/Перейти в лобби", lobbyCom, "lobby", "back");
        addCommand(handler,"Restart the game/Перезапустить игру", restartCom, "restart", "r");
        addCommand(handler, "Destroy your building/Уничтожить строение", destroyCom, "destroy", "dr");
        addCommand(handler, "Leave your team (leaders confirm surrender)/Выйти из команды (лидер подтверждает сдачу)", spectateCom, "spectate", "s", "gg", "die");
        // join/accept/deny now open the same team panel
        addCommand(handler, "Teams: members, requests, joining/Команды: участники, заявки, вступление", teamCom, "team", "join", "j", "accept", "deny", "d");
        addCommand(handler, "Show a leaderboard/Показать лидерборд игроков", topCom, "top", "leaderboard", "lb");
        addCommand(handler, "Guide/Гайд по серверу", guideCom, "guide");
        addCommand(handler, "Check leaderboard position/Узнать место в топе", rankCom, "rank", "place", "pl");
        addCommand(handler, "Payload update vote/Голосование за работу груза", payloadCom, "payload");
        addCommand(handler, "[ADMIN ONLY]Force restart the game", forceCom, "forcerestart", "frestart", "force");
        addCommand(handler,"<teamID> [player]" , "[ADMIN ONLY] Changes specified player's team.(Yours if player is unspecified.)", cTeamCom, "cteam", "changeteam");
        addCommand(handler, "[ADMIN ONLY] Spawn-kill battle log", battleLogCom, "battlelog");
        handler.register("help", "[page]", "Commands", this::sendHelp);
    }
    private static void spectateCommand(Player player) {
        if (roundEnding) return;
        Team playerTeam = player.team();
        if (playerTeam == DEFAULT_TEAM) return;
        TeamInfo info = Cache.teamsInfo.get(playerTeam);
        if (info != null && info.isLeader(player)) {
            MenuManager.confirmSurrender(player);
        } else {
            MenuManager.changeTeam(player, DEFAULT_TEAM);
        }
    }

    private static void sendAvailableTeams(Player player) {
        player.sendMessage("[yellow]Available teams:");
        Set<Integer> teamIds = new HashSet<>();
        Groups.player.forEach(p -> teamIds.add(p.team().id));
        Cache.playerTeams.forEach(entry -> teamIds.add(entry.value.id));
        teamIds.forEach(id -> player.sendMessage("[yellow]" + id));
    }


    @Override
    public void registerServerCommands(CommandHandler handler) {
        handler.register("restart", "Restarts the game", args -> Restart.doRestart());
        handler.register("cbattlelog", "[page|show] [number]", "Battle log of spawn kills: a page of the list, or 'show <#>' for one entry", BattleLog::consoleCommand);
    }

    // creating a new team; null if every player team id is taken
    public Team takeNewTeam() {
        for (Team team : Team.all) {
            if (!TeamInfo.isPlayerTeam(team) || team.active() || Cache.teamsInfo.containsKey(team)) continue;
            // destroyToDerelict kills units over several ticks. Old shots can still deal damage too.
            if (team.data().unitCount > 0 || Groups.bullet.contains(b -> b.team == team)) continue;
            return team;
        }
        return null;
    }

    private boolean nearAnyCore(Tile tile, float distance) {
        float x = tile.worldx(), y = tile.worldy();
        float radius = distance * tilesize;
        for (Teams.TeamData data : state.teams.active) {
            for (CoreBlock.CoreBuild core : data.cores) {
                if (core.within(x, y, radius)) return true;
            }
        }
        return false;
    }

    private boolean nearEnemyCore(Tile tile, float distance, Team team) {
        float x = tile.worldx(), y = tile.worldy();
        float radius = distance * tilesize;
        for (Teams.TeamData data : state.teams.active) {
            if (data.team == team) continue;
            for (CoreBlock.CoreBuild core : data.cores) {
                if (core.within(x, y, radius)) return true;
            }
        }
        return false;
    }

    private boolean isValidSpawn(Tile tile, float minCoreDistance) {
        int x = tile.x, y = tile.y;
        // 5x5 area check instead of one tile check.
        // sadly no more walls breaking.
        for (int i = x - 2; i <= (x+2); i++) {
            for (int j = y - 2; j <= (y+2); j++) {
                Tile curTile = world.tile(i,j);
                if (curTile == null || curTile.floor() == null
                        || curTile.floor().solid || curTile.floor().isDeep() || !curTile.block().isAir()) return false;
            }
        }
        return !nearAnyCore(tile, minCoreDistance);
    }

    // Every ground wave destroys all buildings in the drop zone around its spawn point
    private boolean nearWaveSpawn(Tile tile) {
        if (!state.rules.waves) return false;
        float radius = state.rules.dropZoneRadius + Blocks.coreNucleus.size * tilesize / 2f;
        for (Tile spawn : spawner.getSpawns()) {
            if (spawn.within(tile.worldx(), tile.worldy(), radius)) return true;
        }
        return false;
    }

    private void addCommand(CommandHandler handler, String description, CommandHandler.CommandRunner<Player> logic, String... names){
        helpEntries.add(new HelpEntry(description, names));
        for (String name : names) {
            handler.register(name, description, logic);
        }
    }
    private void addCommand(CommandHandler handler, String params, String description, CommandHandler.CommandRunner<Player> logic, String... names){
        helpEntries.add(new HelpEntry(description, names));
        for (String name : names) {
            handler.register(name, params, description, logic);
        }
    }

    public static class HelpEntry{
        final String[] names;
        final String description;
        HelpEntry(String description, String... names){
            this.description = description;
            this.names = names;
        }
    }

    private void sendHelp(String[] args, Player player){
        int commaPerPage = 15;
        int pages = Math.max(1, Mathf.ceil(helpEntries.size / (float) commaPerPage));
        int page = 1;

        if (args.length > 0) {
            if (!Strings.canParseInt(args[0])) {
                player.sendMessage("[scarlet]Page is number.");
                return;
            }
            page = Strings.parseInt(args[0]);
        }

        if (page < 1 || page > pages) {
            player.sendMessage("[scarlet]Wrong page.");
            return;
        }

        StringBuilder sb = new StringBuilder();
        sb.append("[orange]-- Page ").append(page).append('/').append(pages).append(" --\n");

        int start = (page - 1) * commaPerPage;
        int end = Math.min(start + commaPerPage, helpEntries.size);

        for (int i = start; i < end; i++) {
            HelpEntry entry = helpEntries.get(i);

            ///"/play, /p": commands are orange, the comma is white
            sb.append("[orange]");
            for (int n = 0; n < entry.names.length; n++) {
                if (n > 0) sb.append("[white], [orange]");
                sb.append('/').append(entry.names[n]);
            }

            ///" - description" is white
            sb.append("[white] - ").append(entry.description).append('\n');
        }

        player.sendMessage(sb.toString());
    }
}