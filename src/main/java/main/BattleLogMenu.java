package main;

import arc.struct.ObjectIntMap;
import arc.struct.ObjectMap;
import arc.struct.Seq;
import arc.util.Strings;
import mindustry.game.Team;
import mindustry.gen.Call;
import mindustry.gen.Groups;
import mindustry.gen.Iconc;
import mindustry.gen.Player;
import mindustry.ui.builder.MenuResult;
import mindustry.ui.builder.UiBuilder.TableBuilder;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

import static main.Localisation.local;
import static mindustry.ui.builder.UiBuilder.*;

/**
 * The admin-only /battlelog menu: a paged list of spawn kills, one screen per event
 * and one screen with the other teams that were alive at that moment.
 * The log itself is only ever read through {@link BattleLog#readPage}.
 */
public class BattleLogMenu {

    private static final int PER_PAGE = 6;
    private static final int TOP_ITEMS = 8, TOP_UNITS = 8;
    private static final int MAX_NAME = 14;
    // Wider than the other menus (Ui.WIDTH = 330): team cards with uuids and resources need the room.
    private static final float WIDTH = 440f;
    private static final float PANE_WIDTH = WIDTH + 30f;
    private static final float COPY_BUTTON = 48f;
    private static final float BUTTON_HEIGHT = 48f;
    private static final float ROW_HEIGHT = 58f;
    private static final float NAV_BUTTON = 64f;
    private static final DateTimeFormatter DATE =
            DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm").withZone(ZoneId.systemDefault());

    /** What one admin currently looks at. Only the page that is on screen is kept, never the whole log. */
    private static final class View {
        int page;
        Seq<BattleLog.Entry> entries = new Seq<>();
        BattleLog.Entry entry;
    }

    private static final ObjectMap<String, View> views = new ObjectMap<>();
    private static final ObjectMap<String, String> icons = new ObjectMap<>();
    private static BuilderMenu menu;

    private static BuilderMenu menu() {
        if (menu == null) menu = new BuilderMenu(false, true, BattleLogMenu::action);
        return menu;
    }

    // ---- entry points ----

    public static void show(Player p) {
        if (!p.admin()) return;
        // forget admins that have left
        for (var it = views.keys().toSeq().iterator(); it.hasNext(); ) {
            String uuid = it.next();
            if (Groups.player.find(o -> o.uuid().equals(uuid)) == null) views.remove(uuid);
        }
        views.put(p.uuid(), new View());
        load(p, 0);
    }

    private static void load(Player p, int page) {
        BattleLog.readPage(page, PER_PAGE, result -> {
            // the callback is async: the player may have left or lost admin, or closed the menu
            View view = views.get(p.uuid());
            if (view == null || !p.isAdded() || !p.admin()) return;
            view.page = result.page;
            view.entries = result.entries;
            view.entry = null;
            showList(p, result);
        });
    }

    private static void close(Player p) {
        views.remove(p.uuid());
        menu().hide(p);
    }

    private static void action(Player p, String action, MenuResult result) {
        if (action == null) return;
        if (!p.admin()) {
            close(p);
            return;
        }
        View view = views.get(p.uuid());
        if (view == null) {
            show(p);
            return;
        }

        int split = action.indexOf(':');
        String verb = split < 0 ? action : action.substring(0, split);
        if (verb.equals("copy") && split >= 0) {
            // the menu stays open: only the clipboard and a short toast
            Call.copyToClipboard(p.con, action.substring(split + 1));
            Call.infoToast(p.con, local(p, "uiBattleLogCopied"), 2f);
            return;
        }
        int arg = split < 0 ? -1 : Strings.parseInt(action.substring(split + 1), -1);

        switch (verb) {
            case "open" -> {
                if (arg >= 0 && arg < view.entries.size) {
                    view.entry = view.entries.get(arg);
                    showEvent(p, view);
                }
            }
            case "event" -> {
                if (view.entry != null) showEvent(p, view);
            }
            case "others" -> {
                if (view.entry != null) showOthers(p, view);
            }
            case "prev" -> load(p, view.page - 1);
            case "next" -> load(p, view.page + 1);
            case "list", "refresh" -> load(p, view.page);
            case "close" -> close(p);
            default -> {
            }
        }
    }

    // ---- screen 1: the list ----

    private static void showList(Player p, BattleLog.Page page) {
        TableBuilder top = table();
        top.add(label(page.total == 0
                ? "[lightgray]" + local(p, "uiBattleLogEmpty")
                : "[accent]" + local(p, "uiBattleLogSummary", page.total)).wrap().labelAlign("left").width(WIDTH).padBottom(6f)).row();

        TableBuilder rows = table();
        for (int i = 0; i < page.entries.size; i++) {
            BattleLog.Entry e = page.entries.get(i);
            String text = Ui.colored(team(e.destroyer), shorten(e.destroyer.leader))
                    + " [lightgray]" + Iconc.right + "[] "
                    + Ui.colored(team(e.victim), shorten(e.victim.leader))
                    + "\n[lightgray]" + ago(p, e.time) + "  |  " + local(p, "uiBattleLogGapShort", Ui.duration(e.ageGap));
            rows.add(button(text).style("flatt").clicked("open:" + i).width(WIDTH).height(ROW_HEIGHT).padTop(i == 0 ? 0f : 4f)).row();
        }

        TableBuilder nav = table();
        nav.add(button("" + Iconc.left).style("flatt").clicked("prev").disabled(page.page <= 0).width(NAV_BUTTON).height(BUTTON_HEIGHT));
        nav.add(label("[lightgray]" + local(p, "uiBattleLogPage", page.page + 1, page.pages)).labelAlign("center").width(WIDTH - 2 * NAV_BUTTON - 8f));
        nav.add(button("" + Iconc.right).style("flatt").clicked("next").disabled(page.page >= page.pages - 1).width(NAV_BUTTON).height(BUTTON_HEIGHT));

        TableBuilder bottom = table();
        bottom.add(button(local(p, "uiBattleLogRefresh")).icon("refresh").style("flatt").clicked("refresh").width(WIDTH / 2f - 2f).height(BUTTON_HEIGHT));
        bottom.add(button(local(p, "uiBattleLogClose")).style("flatt").clicked("close").width(WIDTH / 2f - 2f).height(BUTTON_HEIGHT).padLeft(4f));

        TableBuilder screen = table().add(top).row()
                .add(pane().id("battlelog").align("top").width(PANE_WIDTH).growY().add(rows)).row();
        if (page.total > 0) screen.add(nav.padTop(6f)).row();
        screen.add(bottom.padTop(page.total > 0 ? 2f : 6f));
        menu().show(p, local(p, "uiBattleLogTitle"), screen);
    }

    // ---- screen 2: one event ----

    private static void showEvent(Player p, View view) {
        BattleLog.Entry e = view.entry;
        TableBuilder t = table();

        t.add(label("[accent]" + local(p, "uiBattleLogEventTitle")).labelAlign("left").width(WIDTH).padBottom(4f)).row();
        line(t, local(p, "uiBattleLogMap"), esc(e.map));
        line(t, local(p, "uiBattleLogWhen"), DATE.format(Instant.ofEpochMilli(e.time)) + "  (" + ago(p, e.time) + ")");
        line(t, local(p, "uiBattleLogGap"), Ui.duration(e.ageGap));
        if (e.points > 0) line(t, local(p, "uiBattleLogPoints"), "[green]+" + e.points);

        teamCard(t, p, local(p, "uiBattleLogDestroyer"), e.destroyer);
        teamCard(t, p, local(p, "uiBattleLogVictim"), e.victim);

        TableBuilder buttons = table();
        buttons.add(button(local(p, "uiBattleLogOthers", e.others.size)).style("flatt").clicked("others")
                .disabled(e.others.isEmpty()).width(WIDTH).height(BUTTON_HEIGHT)).row();
        buttons.add(button(local(p, "uiBattleLogBack")).style("flatt").clicked("list").width(WIDTH).height(BUTTON_HEIGHT).padTop(4f));

        menu().show(p, local(p, "uiBattleLogTitle"), table()
                .add(pane().id("battlelog").align("top").width(PANE_WIDTH).growY().add(t)).row()
                .add(buttons.padTop(6f)));
    }

    // ---- screen 3: the other teams ----

    private static void showOthers(Player p, View view) {
        BattleLog.Entry e = view.entry;
        TableBuilder t = table();
        t.add(label("[accent]" + local(p, "uiBattleLogOthersTitle")).labelAlign("left").width(WIDTH).padBottom(2f)).row();
        if (e.others.isEmpty()) {
            t.add(label("[lightgray]" + local(p, "uiBattleLogNoOthers")).wrap().labelAlign("left").width(WIDTH)).row();
        }
        for (BattleLog.TeamSnapshot other : e.others) {
            teamCard(t, p, local(p, "uiBattleLogOtherTeam"), other);
        }

        menu().show(p, local(p, "uiBattleLogTitle"), table()
                .add(pane().id("battlelog").align("top").width(PANE_WIDTH).growY().add(t)).row()
                .add(button(local(p, "uiBattleLogBack")).style("flatt").clicked("event").width(WIDTH).height(BUTTON_HEIGHT).padTop(6f)));
    }

    // ---- shared pieces ----

    /** A colour bar, the role and leader, age and rating, members, core items and units of one team. */
    private static void teamCard(TableBuilder t, Player p, String role, BattleLog.TeamSnapshot s) {
        Team team = team(s);
        t.add(table().background("whiteui").color(team.color).width(WIDTH).height(3f).padTop(16f)).row();
        t.add(label("[lightgray]" + role).labelAlign("left").width(WIDTH).padTop(6f)).row();
        // The leader's uuid sits right under the name, with its own copy button: the members list can be
        // empty (nobody saved in the team) and the leader should be copyable anyway.
        TableBuilder leaderRow = table();
        leaderRow.add(label(Ui.colored(team, esc(s.leader)) + (s.leaderUuid != null ? "\n[gray]" + esc(s.leaderUuid) : ""))
                .wrap().labelAlign("left").width(WIDTH - COPY_BUTTON - 4f));
        if (s.leaderUuid != null) {
            leaderRow.add(button("" + Iconc.copy).style("flatt").clicked("copy:" + s.leaderUuid)
                    .width(COPY_BUTTON).height(COPY_BUTTON).padLeft(4f));
        }
        t.add(leaderRow).row();
        t.add(label("[lightgray]" + local(p, "uiBattleLogAge") + " [white]" + Ui.duration(s.age)
                + "   [lightgray]" + local(p, "uiBattleLogRating") + " [white]" + s.rating).labelAlign("left").width(WIDTH).padTop(2f)).row();

        heading(t, local(p, "uiBattleLogMembers", s.members.size));
        if (s.members.isEmpty()) {
            t.add(label("[gray]" + local(p, "uiBattleLogNoMembers")).labelAlign("left").width(WIDTH)).row();
        }
        for (BattleLog.Member m : s.members) {
            boolean leader = m.uuid != null && m.uuid.equals(s.leaderUuid);
            String name = m.name != null ? m.name : leader ? s.leader : null;
            String text = (leader ? "[accent]" + Iconc.star + "[] " : "")
                    + (name != null ? (m.online ? "[white]" : "[lightgray]") + esc(name) : "[gray]?")
                    + (m.online ? "" : " [scarlet](" + local(p, "uiBattleLogOffline") + ")")
                    + "\n[gray]" + esc(m.uuid);
            TableBuilder row = table();
            row.add(label(text).wrap().labelAlign("left").width(WIDTH - COPY_BUTTON - 4f));
            if (m.uuid != null) {
                row.add(button("" + Iconc.copy).style("flatt").clicked("copy:" + m.uuid)
                        .width(COPY_BUTTON).height(COPY_BUTTON).padLeft(4f));
            }
            t.add(row.padTop(2f)).row();
        }

        heading(t, local(p, "uiBattleLogResources"));
        t.add(label(top(p, s.items, TOP_ITEMS, "item")).wrap().labelAlign("left").width(WIDTH)).row();
        heading(t, local(p, "uiBattleLogUnits"));
        t.add(label(top(p, s.units, TOP_UNITS, "unit")).wrap().labelAlign("left").width(WIDTH)).row();
    }

    private static void line(TableBuilder t, String name, String value) {
        t.add(label("[lightgray]" + name + "  [white]" + value).wrap().labelAlign("left").width(WIDTH).padTop(2f)).row();
    }

    private static void heading(TableBuilder t, String text) {
        t.add(label("[accent]" + text).labelAlign("left").width(WIDTH).padTop(8f)).row();
    }

    /** The biggest entries first, "icon amount" each; the rest is folded into "+k more". */
    private static String top(Player p, ObjectIntMap<String> map, int limit, String kind) {
        if (map.isEmpty()) return "[gray]" + local(p, "uiBattleLogNone");
        Seq<String> names = map.keys().toSeq();
        names.sort(n -> -map.get(n, 0));
        StringBuilder sb = new StringBuilder("[white]");
        for (int i = 0; i < Math.min(limit, names.size); i++) {
            if (i > 0) sb.append("   ");
            String name = names.get(i);
            sb.append(icon(kind, name)).append(compact(map.get(name, 0)));
        }
        if (names.size > limit) sb.append("   [lightgray]").append(local(p, "uiBattleLogMore", names.size - limit));
        return sb.toString();
    }

    /** ("item", "phase-fabric") -> Iconc.itemPhaseFabric followed by a space; the plain name if there is none. */
    private static String icon(String kind, String name) {
        String cached = icons.get(kind + ":" + name);
        if (cached != null) return cached;
        String result = name + " ";
        try {
            StringBuilder camel = new StringBuilder(kind);
            boolean upper = true;
            for (char c : name.toCharArray()) {
                if (c == '-') {
                    upper = true;
                } else {
                    camel.append(upper ? Character.toUpperCase(c) : c);
                    upper = false;
                }
            }
            result = Iconc.class.getField(camel.toString()).getChar(null) + " ";
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            // no glyph for this one
        }
        icons.put(kind + ":" + name, result);
        return result;
    }

    private static String compact(int n) {
        if (n >= 1_000_000) return Strings.fixed(n / 1_000_000f, 1) + "M";
        if (n >= 1_000) return Strings.fixed(n / 1_000f, 1) + "k";
        return String.valueOf(n);
    }

    private static String ago(Player p, long time) {
        long seconds = Math.max(0, (System.currentTimeMillis() - time) / 1000);
        long days = seconds / 86400, hours = seconds / 3600 % 24, minutes = seconds / 60 % 60;
        String d = local(p, "uiBattleLogUnitDay"), h = local(p, "uiBattleLogUnitHour"), m = local(p, "uiBattleLogUnitMin");
        if (seconds < 60) return local(p, "uiBattleLogJustNow");
        String text = days > 0 ? days + d + " " + hours + h
                : hours > 0 ? hours + h + " " + minutes + m
                : minutes + m;
        return local(p, "uiBattleLogAgo", text);
    }

    private static Team team(BattleLog.TeamSnapshot s) {
        return Team.get(s.id);
    }

    private static String shorten(String name) {
        String clean = name == null ? "?" : name;
        return esc(clean.length() > MAX_NAME ? clean.substring(0, MAX_NAME - 2) + ".." : clean);
    }

    /** A lone "[" in a name would start a colour tag. */
    private static String esc(String text) {
        return text == null ? "?" : text.replace("[", "[[");
    }
}
