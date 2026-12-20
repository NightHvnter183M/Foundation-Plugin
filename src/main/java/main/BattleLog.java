package main;

import arc.Core;
import arc.Events;
import arc.func.Cons;
import arc.struct.ObjectIntMap;
import arc.struct.ObjectMap;
import arc.struct.Seq;
import arc.util.Log;
import arc.util.Strings;
import arc.util.Time;
import arc.util.serialization.Jval;
import mindustry.game.EventType;
import mindustry.game.Team;
import mindustry.gen.Groups;
import mindustry.gen.Player;
import mindustry.gen.Unit;
import mindustry.type.Item;
import mindustry.world.blocks.storage.CoreBlock;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.IOException;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static mindustry.Vars.content;
import static mindustry.Vars.state;

/**
 * Battle log: remembers "spawn kills", when an old team destroys a much younger one.
 * Nothing is kept in memory: every event goes straight to battlelog.jsonl (one JSON object per line)
 * and readers load the file again. Entries older than a week are purged.
 */
public class BattleLog {

    /** The destroyer's team must be at least this much older than the victim's. */
    public static final int MIN_AGE_GAP_SECONDS = 20 * 60;
    /** The destroyer must have damaged the victim this recently. */
    private static final long RECENT_DAMAGE_MS = 5 * 60 * 1000L;
    /** The same destroyer leader -> victim leader is logged at most once in this window. */
    private static final long REPEAT_MS = 5 * 60 * 1000L;
    private static final long KEEP_MS = 7L * 24 * 60 * 60 * 1000;
    private static final long PURGE_EVERY_MS = 60 * 60 * 1000L;
    private static final String FILE_NAME = "battlelog.jsonl";

    // victim team -> attacker team -> last damage, Time.millis(). Cleared with the team.
    private static final ObjectMap<Team, ObjectMap<Team, Long>> lastDamage = new ObjectMap<>();
    // "destroyerLeaderUuid>victimLeaderUuid" -> when it was last logged. Lost on restart, on purpose.
    private static final ObjectMap<String, Long> lastLogged = new ObjectMap<>();
    // Core items of a team whose core is under fire, copied at most once a second. Mindustry empties a team's
    // items when its last core dies, so this is the only way to know what the victim had.
    private static final ObjectMap<Team, ObjectIntMap<String>> itemsUnderFire = new ObjectMap<>();
    private static final ObjectMap<Team, Long> itemsCopiedAt = new ObjectMap<>();
    private static final long ITEM_COPY_MS = 1000L;
    private static long lastPurge;

    // All file access runs here, in order, off the game thread.
    private static final ExecutorService io = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "Foundation-BattleLog");
        thread.setDaemon(true);
        return thread;
    });

    // ---- data the readers get ----

    public static final class Member {
        public final String name, uuid;
        public final boolean online;

        Member(String name, String uuid, boolean online) {
            this.name = name;
            this.uuid = uuid;
            this.online = online;
        }
    }

    public static final class TeamSnapshot {
        /** Team id, colour via Team.get(id).color. Ids are reused, so this only means something inside the entry. */
        public int id;
        public String leader, leaderUuid;
        public Seq<Member> members = new Seq<>();
        /** Team age in seconds. */
        public int age;
        public int rating;
        /** Core items by item name (e.g. "copper"), only non-zero ones. */
        public ObjectIntMap<String> items = new ObjectIntMap<>();
        /** Units by unit type name (e.g. "dagger"). */
        public ObjectIntMap<String> units = new ObjectIntMap<>();
    }

    public static final class Entry {
        /** Real time of the event, epoch millis. */
        public long time;
        public String map;
        /** Destroyer's age minus victim's age, seconds. */
        public int ageGap;
        /** Points each destroyer player got (0 if none). */
        public int points;
        public TeamSnapshot destroyer, victim;
        /** Every other player team alive at that moment. */
        public Seq<TeamSnapshot> others = new Seq<>();
    }

    public static final class Page {
        /** Newest first. */
        public final Seq<Entry> entries;
        /** page is 0-based; total = number of entries in the whole log. */
        public final int page, pages, total;

        Page(Seq<Entry> entries, int page, int pages, int total) {
            this.entries = entries;
            this.page = page;
            this.pages = pages;
            this.total = total;
        }
    }

    // ---- recording ----

    public static void init() {
        Events.on(EventType.ResetEvent.class, e -> {
            lastDamage.clear();
            itemsUnderFire.clear();
            itemsCopiedAt.clear();
        });

        Events.on(EventType.BuildDamageEvent.class, e -> {
            if (e.source == null || e.build == null) return;
            noteDamage(e.build.team, e.source.team);
            if (e.build instanceof CoreBlock.CoreBuild core && TeamInfo.isPlayerTeam(core.team)) copyItemsUnderFire(core);
        });
        Events.on(EventType.UnitDamageEvent.class, e -> {
            if (e.bullet != null && e.unit != null) noteDamage(e.unit.team, e.bullet.team);
        });

        io.execute(BattleLog::purgeNow);
    }

    private static void noteDamage(Team victim, Team attacker) {
        if (victim == attacker || !TeamInfo.isPlayerTeam(victim) || !TeamInfo.isPlayerTeam(attacker)) return;
        ObjectMap<Team, Long> byAttacker = lastDamage.get(victim);
        if (byAttacker == null) {
            byAttacker = new ObjectMap<>();
            lastDamage.put(victim, byAttacker);
        }
        byAttacker.put(attacker, Time.millis());
    }

    private static void copyItemsUnderFire(CoreBlock.CoreBuild core) {
        long now = Time.millis();
        Long last = itemsCopiedAt.get(core.team);
        if (last != null && now - last < ITEM_COPY_MS) return;
        itemsCopiedAt.put(core.team, now);
        itemsUnderFire.put(core.team, itemsOf(core));
    }

    private static ObjectIntMap<String> itemsOf(CoreBlock.CoreBuild core) {
        ObjectIntMap<String> items = new ObjectIntMap<>();
        if (core.items == null) return items;
        for (Item item : content.items()) {
            int amount = core.items.get(item);
            if (amount > 0) items.put(item.name, amount);
        }
        return items;
    }

    private static int total(ObjectIntMap<String> items) {
        int sum = 0;
        for (var e : items) sum += e.value;
        return sum;
    }

    /** A team is gone: its id may be reused by a new team, so its damage history must not carry over. */
    public static void forgetTeam(Team team) {
        lastDamage.remove(team);
        for (var entry : lastDamage) entry.value.remove(team);
        itemsUnderFire.remove(team);
        itemsCopiedAt.remove(team);
    }

    /** Called when a victim's last main core is destroyed and a player team gets the credit, before the victim is removed. */
    public static void onDestroyed(Team victim, Team destroyer, int points) {
        if (!TeamInfo.isPlayerTeam(victim) || !TeamInfo.isPlayerTeam(destroyer) || victim == destroyer) return;
        TeamInfo victimInfo = Cache.teamsInfo.get(victim), destroyerInfo = Cache.teamsInfo.get(destroyer);
        if (victimInfo == null || destroyerInfo == null) return;

        int gap = destroyerInfo.lifetimeSeconds() - victimInfo.lifetimeSeconds();
        if (gap < MIN_AGE_GAP_SECONDS) return;

        long now = Time.millis();
        ObjectMap<Team, Long> byAttacker = lastDamage.get(victim);
        long damagedAt = byAttacker == null ? 0L : byAttacker.get(destroyer, 0L);
        if (damagedAt == 0L || now - damagedAt > RECENT_DAMAGE_MS) return;

        String key = leaderKey(destroyer, destroyerInfo) + ">" + leaderKey(victim, victimInfo);
        for (var it = lastLogged.entries().iterator(); it.hasNext(); ) {
            if (now - it.next().value >= REPEAT_MS) it.remove();
        }
        if (lastLogged.containsKey(key)) return;
        lastLogged.put(key, now);

        Entry entry = new Entry();
        entry.time = System.currentTimeMillis();
        entry.map = state.map == null ? "?" : state.map.plainName();
        entry.ageGap = gap;
        entry.points = points;
        entry.destroyer = snapshot(destroyer);
        entry.victim = snapshot(victim);
        for (var info : Cache.teamsInfo) {
            Team team = info.key;
            if (team != victim && team != destroyer && TeamInfo.isPlayerTeam(team)) entry.others.add(snapshot(team));
        }

        String line = toJson(entry).toString(Jval.Jformat.plain);
        io.execute(() -> append(line));
        Log.info("[Foundation] Battle log: @ destroyed @ (age gap @)", entry.destroyer.leader, entry.victim.leader, Ui.duration(gap));
    }

    private static String leaderKey(Team team, TeamInfo info) {
        return info.getLeaderUuid() != null ? info.getLeaderUuid() : "team#" + team.id;
    }

    private static TeamSnapshot snapshot(Team team) {
        TeamSnapshot s = new TeamSnapshot();
        TeamInfo info = Cache.teamsInfo.get(team);
        s.id = team.id;
        s.leaderUuid = info == null ? null : info.getLeaderUuid();
        Player leader = Ui.onlineLeader(team);
        s.leader = leader != null ? Strings.stripColors(leader.name)
                : info != null && info.getLeaderName() != null ? info.getLeaderName() : "#" + team.id;
        s.age = info == null ? 0 : info.lifetimeSeconds();
        s.rating = Math.round(PointsManager.teamRating(team));

        // Members: everyone whose saved team is this one, online or not (names are known only for online ones).
        for (var member : Cache.playerTeams) {
            if (member.value != team) continue;
            Player online = Groups.player.find(p -> p.uuid().equals(member.key));
            s.members.add(new Member(online == null ? null : Strings.stripColors(online.name), member.key, online != null));
        }

        // A team that just lost its main core: what it had while the core was under fire, if that's more.
        CoreBlock.CoreBuild core = team.core();
        if (core != null) s.items = itemsOf(core);
        ObjectIntMap<String> beforeDeath = itemsUnderFire.get(team);
        if (beforeDeath != null && !TeamDestroyTracker.hasMainCore(team) && total(beforeDeath) > total(s.items)) {
            s.items = beforeDeath;
        }
        for (Unit unit : team.data().units) {
            s.units.increment(unit.type.name);
        }
        return s;
    }

    // ---- reading ----

    /** Loads one page (0-based, newest first) off the game thread; the callback runs on the game thread. */
    public static void readPage(int page, int perPage, Cons<Page> callback) {
        io.execute(() -> {
            Seq<Entry> all = readAll();
            int total = all.size;
            int pages = Math.max(1, (total + perPage - 1) / perPage);
            int p = Math.max(0, Math.min(page, pages - 1));
            Seq<Entry> slice = new Seq<>();
            for (int i = p * perPage; i < Math.min(total, (p + 1) * perPage); i++) slice.add(all.get(i));
            Page result = new Page(slice, p, pages, total);
            Core.app.post(() -> callback.get(result));
        });
    }

    /** Whole log, newest first. Only call on the io thread. */
    private static Seq<Entry> readAll() {
        Seq<Entry> entries = new Seq<>();
        File file = file();
        if (!file.exists()) return entries;
        long oldest = System.currentTimeMillis() - KEEP_MS;
        try (BufferedReader reader = new BufferedReader(new FileReader(file, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) continue;
                try {
                    Entry entry = fromJson(Jval.read(line));
                    if (entry.time >= oldest) entries.add(entry);
                } catch (Exception e) {
                    Log.warn("[Foundation] Skipping a broken battle log line: @", e.getMessage());
                }
            }
        } catch (IOException e) {
            Log.err("[Foundation] Could not read the battle log", e);
        }
        entries.reverse();
        return entries;
    }

    // ---- server console: cbattlelog [page] / cbattlelog show <number> ----

    private static final int CONSOLE_PAGE = 10;
    private static final java.time.format.DateTimeFormatter DATE =
            java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(java.time.ZoneId.systemDefault());

    public static void consoleCommand(String[] args) {
        if (args.length > 0 && args[0].equalsIgnoreCase("show")) {
            int number = args.length > 1 && Strings.canParseInt(args[1]) ? Strings.parseInt(args[1]) : -1;
            if (number < 1) {
                Log.info("Usage: cbattlelog show <number> (the # from the list)");
                return;
            }
            readPage(number - 1, 1, page -> {
                if (page.total < number) {
                    Log.info("No battle log entry #@ (there are @).", number, page.total);
                    return;
                }
                Entry e = page.entries.first();
                Log.info("Battle log #@ - @, map @", number, DATE.format(java.time.Instant.ofEpochMilli(e.time)), e.map);
                Log.info("Age gap @, +@ points each", Ui.duration(e.ageGap), e.points);
                logTeam("DESTROYER", e.destroyer);
                logTeam("VICTIM", e.victim);
                for (TeamSnapshot other : e.others) logTeam("other", other);
            });
            return;
        }
        int pageNumber = args.length > 0 && Strings.canParseInt(args[0]) ? Strings.parseInt(args[0]) : 1;
        readPage(pageNumber - 1, CONSOLE_PAGE, page -> {
            if (page.total == 0) {
                Log.info("The battle log is empty.");
                return;
            }
            Log.info("Battle log, page @/@ (@ entries, newest first):", page.page + 1, page.pages, page.total);
            for (int i = 0; i < page.entries.size; i++) {
                Entry e = page.entries.get(i);
                Log.info("  #@  @  @ (@) destroyed @ (@), gap @, +@ pts, map @",
                        page.page * CONSOLE_PAGE + i + 1, DATE.format(java.time.Instant.ofEpochMilli(e.time)),
                        e.destroyer.leader, Ui.duration(e.destroyer.age), e.victim.leader, Ui.duration(e.victim.age),
                        Ui.duration(e.ageGap), e.points, e.map);
            }
            Log.info("Details: cbattlelog show <#>");
        });
    }

    private static void logTeam(String role, TeamSnapshot s) {
        Log.info("  [@] @ (team #@, leader uuid @) age @, rating @", role, s.leader, s.id, s.leaderUuid, Ui.duration(s.age), s.rating);
        StringBuilder members = new StringBuilder();
        for (Member m : s.members) {
            if (members.length() > 0) members.append(", ");
            members.append(m.name != null ? m.name : "(offline)").append(' ').append(m.uuid);
        }
        Log.info("      members: @", members.length() == 0 ? "-" : members);
        Log.info("      items: @", counts(s.items));
        Log.info("      units: @", counts(s.units));
    }

    private static String counts(ObjectIntMap<String> map) {
        if (map.size == 0) return "-";
        Seq<ObjectIntMap.Entry<String>> sorted = new Seq<>();
        for (var e : map) {
            ObjectIntMap.Entry<String> copy = new ObjectIntMap.Entry<>();
            copy.key = e.key;
            copy.value = e.value;
            sorted.add(copy);
        }
        sorted.sort(e -> -e.value); // biggest first
        StringBuilder out = new StringBuilder();
        for (var e : sorted) {
            if (out.length() > 0) out.append(", ");
            out.append(e.key).append(' ').append(e.value);
        }
        return out.toString();
    }

    // ---- file ----

    private static File file() {
        File dir = Core.settings.getDataDirectory().child("mods/Foundation").file();
        if (!dir.exists()) dir.mkdirs();
        return new File(dir, FILE_NAME);
    }

    private static void append(String line) {
        try (PrintWriter out = new PrintWriter(new FileWriter(file(), StandardCharsets.UTF_8, true))) {
            out.println(line);
        } catch (IOException e) {
            Log.err("[Foundation] Could not write the battle log", e);
        }
        if (System.currentTimeMillis() - lastPurge > PURGE_EVERY_MS) purgeNow();
    }

    /** Rewrites the file without entries older than a week. Only call on the io thread. */
    private static void purgeNow() {
        lastPurge = System.currentTimeMillis();
        File file = file();
        if (!file.exists()) return;
        long oldest = lastPurge - KEEP_MS;
        Seq<String> keep = new Seq<>();
        int dropped = 0;
        try (BufferedReader reader = new BufferedReader(new FileReader(file, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) continue;
                long time;
                try {
                    time = Jval.read(line).getLong("time", 0L);
                } catch (Exception e) {
                    time = 0L; // unreadable lines go too
                }
                if (time >= oldest) keep.add(line);
                else dropped++;
            }
        } catch (IOException e) {
            Log.err("[Foundation] Could not read the battle log for purging", e);
            return;
        }
        if (dropped == 0) return;

        File tmp = new File(file.getParentFile(), FILE_NAME + ".tmp");
        try (PrintWriter out = new PrintWriter(new FileWriter(tmp, StandardCharsets.UTF_8))) {
            for (String line : keep) out.println(line);
        } catch (IOException e) {
            Log.err("[Foundation] Could not purge the battle log", e);
            return;
        }
        try {
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
            Log.info("[Foundation] Battle log: purged @ entries older than a week.", dropped);
        } catch (IOException e) {
            Log.err("[Foundation] Could not replace the battle log", e);
        }
    }

    // ---- JSON ----

    private static Jval toJson(Entry e) {
        Jval j = Jval.newObject();
        j.put("time", e.time);
        j.put("map", e.map);
        j.put("ageGap", e.ageGap);
        j.put("points", e.points);
        j.put("destroyer", toJson(e.destroyer));
        j.put("victim", toJson(e.victim));
        Jval others = Jval.newArray();
        for (TeamSnapshot s : e.others) others.add(toJson(s));
        j.put("others", others);
        return j;
    }

    private static Jval toJson(TeamSnapshot s) {
        Jval j = Jval.newObject();
        j.put("id", s.id);
        if (s.leader != null) j.put("leader", s.leader);
        if (s.leaderUuid != null) j.put("leaderUuid", s.leaderUuid);
        j.put("age", s.age);
        j.put("rating", s.rating);
        Jval members = Jval.newArray();
        for (Member m : s.members) {
            Jval mj = Jval.newObject();
            if (m.name != null) mj.put("name", m.name);
            mj.put("uuid", m.uuid);
            mj.put("online", m.online);
            members.add(mj);
        }
        j.put("members", members);
        j.put("items", toJson(s.items));
        j.put("units", toJson(s.units));
        return j;
    }

    private static Jval toJson(ObjectIntMap<String> map) {
        Jval j = Jval.newObject();
        for (var e : map) j.put(e.key, e.value);
        return j;
    }

    private static Entry fromJson(Jval j) {
        Entry e = new Entry();
        e.time = j.getLong("time", 0L);
        e.map = j.getString("map", "?");
        e.ageGap = j.getInt("ageGap", 0);
        e.points = j.getInt("points", 0);
        e.destroyer = snapshotFromJson(j.get("destroyer"));
        e.victim = snapshotFromJson(j.get("victim"));
        Jval others = j.get("others");
        if (others != null && others.isArray()) {
            for (Jval o : others.asArray()) e.others.add(snapshotFromJson(o));
        }
        return e;
    }

    private static TeamSnapshot snapshotFromJson(Jval j) {
        TeamSnapshot s = new TeamSnapshot();
        if (j == null || !j.isObject()) return s;
        s.id = j.getInt("id", 0);
        s.leader = j.getString("leader", null);
        s.leaderUuid = j.getString("leaderUuid", null);
        s.age = j.getInt("age", 0);
        s.rating = j.getInt("rating", 0);
        Jval members = j.get("members");
        if (members != null && members.isArray()) {
            for (Jval m : members.asArray()) {
                s.members.add(new Member(m.getString("name", null), m.getString("uuid", null), m.getBool("online", false)));
            }
        }
        readCounts(j.get("items"), s.items);
        readCounts(j.get("units"), s.units);
        return s;
    }

    private static void readCounts(Jval j, ObjectIntMap<String> into) {
        if (j == null || !j.isObject()) return;
        for (var e : j.asObject()) into.put(e.key, e.value.asInt());
    }
}
