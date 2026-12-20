package main;

import arc.Events;
import arc.graphics.Color;
import arc.math.Angles;
import arc.math.Mathf;
import arc.struct.ObjectMap;
import arc.struct.Seq;
import arc.util.Log;
import arc.util.Time;
import mindustry.Vars;
import mindustry.content.Fx;
import mindustry.entities.Mover;
import mindustry.entities.Units;
import mindustry.entities.abilities.Ability;
import mindustry.entities.abilities.EnergyFieldAbility;
import mindustry.entities.abilities.ForceFieldAbility;
import mindustry.entities.abilities.RepairFieldAbility;
import mindustry.entities.abilities.ShieldArcAbility;
import mindustry.entities.abilities.ShieldRegenFieldAbility;
import mindustry.entities.abilities.StatusFieldAbility;
import mindustry.entities.bullet.BulletType;
import mindustry.entities.units.WeaponMount;
import mindustry.game.EventType;
import mindustry.gen.Building;
import mindustry.gen.Bullet;
import mindustry.gen.Call;
import mindustry.gen.CreateBulletCallPacket;
import mindustry.gen.Groups;
import mindustry.gen.Healthc;
import mindustry.gen.Payloadc;
import mindustry.gen.Sounds;
import mindustry.gen.Teamc;
import mindustry.gen.Unit;
import mindustry.net.NetConnection;
import mindustry.type.Weapon;
import mindustry.type.weapons.RepairBeamWeapon;
import mindustry.world.blocks.payloads.Payload;
import mindustry.world.blocks.payloads.UnitPayload;

import java.lang.reflect.Field;

import static mindustry.Vars.state;

public class PayloadWeapons {

    private static final float RETARGET_TIME = 15f;
    private static final float SLOT_RADIUS = 0.3f;
    private static final float BEAM_EFFECT_TIME = 20f;

    private static final Seq<Unit> carriers = new Seq<>();
    private static final ObjectMap<String, Field> fields = new ObjectMap<>();
    private static boolean beamPulse;
    private static float scanDelay;
    private static int round;

    public static void init() {
        Events.run(EventType.Trigger.update, PayloadWeapons::update);
        Events.on(EventType.ResetEvent.class, event -> {
            round++;
            carriers.clear();
            scanDelay = 0f;
        });
        Events.on(EventType.PickupEvent.class, event -> {
            if (event.carrier instanceof Payloadc) carriers.addUnique(event.carrier);
            if (event.unit == null) return;
            for (WeaponMount mount : event.unit.mounts) {
                mount.reload = Mathf.random(mount.weapon.reload);
            }
        });
    }

    private static boolean enabled() {
        return state.isPlaying() && !Resources.roundEnding && state.rules.unitPayloadUpdate;
    }

    private static void update() {
        if (!enabled()) return;

        beamPulse = (int) (Time.time / BEAM_EFFECT_TIME) != (int) ((Time.time - Time.delta) / BEAM_EFFECT_TIME);

        // Pickups are immediate. Also catch loaded saves and transfers without a PickupEvent.
        scanDelay -= Time.delta;
        if (scanDelay <= 0f) {
            carriers.clear();
            Groups.unit.each(u -> u instanceof Payloadc p && p.hasPayload(), carriers::add);
            scanDelay = RETARGET_TIME;
        }
        for (int i = carriers.size - 1; i >= 0; i--) {
            Unit carrier = carriers.get(i);
            if (!carrier.isValid() || !((Payloadc) carrier).hasPayload()) {
                carriers.remove(i);
                continue;
            }
            Seq<Payload> payloads = ((Payloadc) carrier).payloads();
            int count = payloads.count(p -> p instanceof UnitPayload);
            for (int j = 0, slot = 0; j < payloads.size; j++) {
                if (payloads.get(j) instanceof UnitPayload payload) {
                    updateCarried(carrier, payload.unit, slot++, count);
                }
            }
        }
    }

    private static void updateCarried(Unit carrier, Unit unit, int slot, int count) {
        if (unit == null || unit.type == null) return;

        place(carrier, unit, slot, count);
        unit.vel.setZero();

        boolean shooting = false;
        for (WeaponMount mount : unit.mounts) {
            Weapon weapon = mount.weapon;
            if (weapon instanceof RepairBeamWeapon beam) {
                updateBeam(unit, mount, beam);
                continue;
            }
            if (!canFire(weapon)) continue;

            mount.reload = Math.max(mount.reload - Time.delta * unit.reloadMultiplier, 0f);

            float mountX = unit.x + Angles.trnsx(unit.rotation - 90f, weapon.x, weapon.y);
            float mountY = unit.y + Angles.trnsy(unit.rotation - 90f, weapon.x, weapon.y);
            float range = weapon.range();
            boolean air = unit.type.targetAir && weapon.bullet.collidesAir;
            boolean ground = unit.type.targetGround && weapon.bullet.collidesGround;
            boolean heals = heals(weapon);

            if (mount.target != null && invalid(unit, mount.target, mountX, mountY, range, air, ground)) {
                mount.target = null;
            }
            if (mount.target == null || heals) {
                mount.retarget -= Time.delta;
                if (mount.retarget <= 0f) {
                    mount.retarget = RETARGET_TIME;
                    Teamc found = findTarget(unit, mountX, mountY, range, air, ground, heals);
                    if (found != null) mount.target = found;
                }
            }

            boolean ready = mount.target != null && unit.canShoot() && canShootAtSpeed(weapon, carrier.vel.len());
            float warmup = ready ? 1f : 0f;
            mount.warmup = weapon.linearWarmup
                    ? Mathf.approachDelta(mount.warmup, warmup, weapon.shootWarmupSpeed)
                    : Mathf.lerpDelta(mount.warmup, warmup, weapon.shootWarmupSpeed);
            if (!ready) continue;
            shooting = true;
            mount.aimX = mount.target.x();
            mount.aimY = mount.target.y();
            if (mount.reload > 0f || mount.warmup < weapon.minWarmup) continue;

            mount.reload = weapon.reload;
            shoot(carrier, unit, mount, slot, count);
        }
        unit.isShooting = shooting;
        updateAbilities(unit);
    }

    private static void place(Unit carrier, Unit unit, int slot, int count) {
        float radius = count > 1 ? carrier.hitSize * SLOT_RADIUS : 0f;
        float angle = carrier.rotation + 360f * slot / count;
        unit.set(carrier.x + Angles.trnsx(angle, radius), carrier.y + Angles.trnsy(angle, radius));
        // and faces the same way as the carrier, as the carrier itself sets it
        unit.rotation = carrier.rotation;
    }

    static boolean canShootAtSpeed(Weapon weapon, float speed) {
        return speed >= weapon.minShootVelocity && (weapon.maxShootVelocity < 0f || speed <= weapon.maxShootVelocity);
    }

    private static boolean canFire(Weapon weapon) {
        BulletType bullet = weapon.bullet;
        return bullet != null && weapon.controllable && weapon.aiControllable && !weapon.noAttack
                && !weapon.autoTarget && !weapon.shootOnDeath && !bullet.killShooter;
    }

    private static boolean heals(Weapon weapon) {
        return weapon.bullet.heals() && weapon.bullet.collidesTeam;
    }

    private static boolean invalid(Unit unit, Teamc target, float x, float y, float range, boolean air, boolean ground) {
        if (target.team() == unit.team) {
            // a building being repaired, until it is repaired
            return !(target instanceof Building b) || !b.isValid() || !b.damaged() || !b.within(x, y, range + b.hitSize() / 2f);
        }
        return Units.invalidateTarget(target, unit.team, x, y, range) || (target instanceof Unit u && !u.checkTarget(air, ground));
    }

    private static Teamc findTarget(Unit unit, float x, float y, float range, boolean air, boolean ground, boolean heals) {
        if (heals) {
            Building damaged = Units.findAllyTile(unit.team, x, y, range, b -> b.damaged() && !b.isHealSuppressed());
            if (damaged != null) return damaged;
        }
        if (!air && !ground) return null;
        return Units.closestTarget(unit.team, x, y, range, u -> u.checkTarget(air, ground), b -> ground);
    }

    private static void shoot(Unit carrier, Unit unit, WeaponMount mount, int slot, int count) {
        float[] lastDelay = {-1f};
        mount.weapon.shoot.shoot(mount.barrelCounter, (xOffset, yOffset, angleOffset, delay, mover) -> {
            mount.totalShots++;
            boolean effects = delay != lastDelay[0];
            lastDelay[0] = delay;
            if (delay > 0f) {
                int shotRound = round;
                Time.run(delay, () -> {
                    if (shotRound != round || !enabled() || !unit.canShoot() || !isCarrying(carrier, unit)) return;
                    place(carrier, unit, slot, count);
                    bullet(unit, mount, xOffset, yOffset, angleOffset, mover, effects);
                });
            } else {
                bullet(unit, mount, xOffset, yOffset, angleOffset, mover, effects);
            }
        }, () -> mount.barrelCounter++);
    }

    private static boolean isCarrying(Unit carrier, Unit unit) {
        return carrier.isValid() && ((Payloadc) carrier).payloads().contains(p -> p instanceof UnitPayload up && up.unit == unit);
    }

    private static void bullet(Unit unit, WeaponMount mount, float xOffset, float yOffset, float angleOffset, Mover mover, boolean effects) {
        Weapon weapon = mount.weapon;
        BulletType type = weapon.bullet;

        if (mount.target instanceof Healthc target && target.isValid()) {
            mount.aimX = mount.target.x();
            mount.aimY = mount.target.y();
        }
        unit.aimX = mount.aimX;
        unit.aimY = mount.aimY;

        float mountX = unit.x + Angles.trnsx(unit.rotation - 90f, weapon.x, weapon.y);
        float mountY = unit.y + Angles.trnsy(unit.rotation - 90f, weapon.x, weapon.y);
        float weaponRotation = Angles.angle(mountX, mountY, mount.aimX, mount.aimY) - 90f;
        float xSpread = Mathf.range(weapon.xRand);
        float bulletX = mountX + Angles.trnsx(weaponRotation, weapon.shootX + xOffset + xSpread, weapon.shootY + yOffset);
        float bulletY = mountY + Angles.trnsy(weaponRotation, weapon.shootX + xOffset + xSpread, weapon.shootY + yOffset);
        float angle = Angles.angle(bulletX, bulletY, mount.aimX, mount.aimY) + angleOffset
                + Mathf.range(weapon.inaccuracy + type.inaccuracy);
        float velocityScl = 1f - weapon.velocityRnd + Mathf.random(weapon.velocityRnd);
        float lifetimeScl = type.scaleLife ? Mathf.clamp(Mathf.dst(bulletX, bulletY, mount.aimX, mount.aimY) / type.range) : 1f;

        Bullet bullet = type.create(unit, unit.team, bulletX, bulletY, angle, -1f, velocityScl, lifetimeScl, null, mover, mount.aimX, mount.aimY);

        if (!Vars.net.server()) return;

        CreateBulletCallPacket packet = null;
        if (bullet != null) {
            packet = new CreateBulletCallPacket();
            packet.type = type;
            packet.team = unit.team;
            packet.x = bulletX;
            packet.y = bulletY;
            packet.angle = angle;
            packet.damage = bullet.damage;
            packet.velocityScl = velocityScl;
            packet.lifetimeScl = lifetimeScl;
        }

        // Leave room for a projectile to fly into view. The server always simulates the shot.
        float margin = Math.max(weapon.range(), type.range) + 80f;
        for (var player : Groups.player) {
            NetConnection con = player.con;
            if (con == null || !inView(con, bulletX, bulletY, margin)) continue;
            if (packet != null) con.send(packet, false);
            if (!effects) continue;
            if (type.shootEffect != Fx.none) Call.effect(con, type.shootEffect, bulletX, bulletY, angle, type.hitColor);
            if (type.smokeEffect != Fx.none) Call.effect(con, type.smokeEffect, bulletX, bulletY, angle, type.hitColor);
            if (weapon.shootSound != Sounds.none) {
                Call.soundAt(con, weapon.shootSound, bulletX, bulletY, weapon.shootSoundVolume,
                        Mathf.random(weapon.soundPitchMin, weapon.soundPitchMax));
            }
        }
    }

    static boolean inView(NetConnection con, float x, float y, float margin) {
        return con.viewWidth <= 0f || con.viewHeight <= 0f
                || (Math.abs(x - con.viewX) <= con.viewWidth / 2f + margin
                && Math.abs(y - con.viewY) <= con.viewHeight / 2f + margin);
    }

    private static void updateBeam(Unit unit, WeaponMount mount, RepairBeamWeapon beam) {
        beam.update(unit, mount);

        if (!beamPulse || !Vars.net.server() || !(mount.target instanceof Healthc target)
                || ((RepairBeamWeapon.HealBeamMount) mount).strength < 0.5f) return;
        float x = unit.x + Angles.trnsx(unit.rotation - 90f, beam.x, beam.y);
        float y = unit.y + Angles.trnsy(unit.rotation - 90f, beam.x, beam.y);
        Call.effect(Fx.pointBeam, x, y, 0f, beam.laserColor, target);
        if (target instanceof Building b) {
            Call.effect(beam.healEffect, b.x, b.y, 0f, beam.healColor, b.block);
        } else {
            Call.effect(Fx.heal, target.getX(), target.getY(), 0f, beam.healColor);
        }
    }

    private static void updateAbilities(Unit unit) {
        for (Ability ability : unit.abilities) {
            if (ability instanceof ForceFieldAbility || ability instanceof ShieldArcAbility) continue;

            boolean show = Vars.net.server() && (ability instanceof EnergyFieldAbility || ability instanceof RepairFieldAbility
                    || ability instanceof ShieldRegenFieldAbility || ability instanceof StatusFieldAbility);
            float before = show ? timer(ability) : Float.NaN;
            ability.update(unit);
            // its timer went back: the ability went off in this tick
            if (show && timer(ability) < before) showAbility(unit, ability);
        }
    }

    private static void showAbility(Unit unit, Ability ability) {
        if (ability instanceof EnergyFieldAbility field) {
            if (!flag(field, "anyNearby")) return;
            float rx = unit.x + Angles.trnsx(unit.rotation - 90f, field.x, field.y);
            float ry = unit.y + Angles.trnsy(unit.rotation - 90f, field.x, field.y);
            // the units and buildings it has just healed or hit, nearest first
            Seq<Healthc> targets = staticSeq(EnergyFieldAbility.class, "all");
            for (int i = 0; i < Math.min(targets.size, field.maxTargets); i++) {
                Healthc target = targets.get(i);
                Call.effect(field.damageEffect, rx, ry, 0f, field.color, target);
                if (target instanceof Building b && b.team == unit.team) {
                    Call.effect(Fx.healBlockFull, b.x, b.y, 0f, field.color, b.block);
                }
            }
            Call.soundAt(field.shootSound, rx, ry, 1f, 1f + Mathf.range(0.1f));
        } else if (ability instanceof RepairFieldAbility field) {
            if (!flag(field, "hasHealed")) return;
            Seq<Unit> healed = staticSeq(RepairFieldAbility.class, "targets");
            for (Unit other : healed) {
                Call.effect(field.healEffect, other.x, other.y, 0f, Color.white);
            }
            Call.effect(field.activeEffect, unit.x, unit.y, field.range, Color.white);
            Call.soundAt(field.sound, unit.x, unit.y, field.soundVolume, 1f + Mathf.range(0.1f));
        } else if (ability instanceof ShieldRegenFieldAbility field) {
            if (!flag(field, "applied")) return;
            Call.effect(field.activeEffect, unit.x, unit.y, 0f, unit.type.shieldColor(unit));
            Call.soundAt(field.sound, unit.x, unit.y, field.soundVolume, 1f + Mathf.range(0.1f));
        } else if (ability instanceof StatusFieldAbility field) {
            float x = unit.x + Angles.trnsx(unit.rotation, field.effectY, field.effectX);
            float y = unit.y + Angles.trnsy(unit.rotation, field.effectY, field.effectX);
            Call.effect(field.activeEffect, x, y, field.effectSizeParam ? field.range : unit.rotation, field.color);
        }
    }


    // A changed field only disables its visual effect. Report it once, never on every tick.
    private static void unavailable(Class<?> type, String name) {
        String key = type.getName() + '#' + name;
        fields.put(key, null);
        Log.warn("[Foundation] Unable to read @ for payload effects", key);
    }

    private static float timer(Ability ability) {
        Field field = field(ability.getClass(), ability instanceof RepairFieldAbility ? "healTimer" : "timer");
        try {
            return field == null ? Float.NaN : field.getFloat(ability);
        } catch (Exception e) {
            unavailable(ability.getClass(), field.getName());
            return Float.NaN;
        }
    }

    private static boolean flag(Object object, String name) {
        Field field = field(object.getClass(), name);
        try {
            return field != null && field.getBoolean(object);
        } catch (Exception e) {
            unavailable(object.getClass(), name);
            return false;
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> Seq<T> staticSeq(Class<?> type, String name) {
        Field field = field(type, name);
        try {
            Object value = field == null ? null : field.get(null);
            return value instanceof Seq<?> seq ? (Seq<T>) seq : new Seq<>();
        } catch (Exception e) {
            unavailable(type, name);
            return new Seq<>();
        }
    }

    private static Field field(Class<?> type, String name) {
        String key = type.getName() + '#' + name;
        if (fields.containsKey(key)) return fields.get(key);
        Field found = null;
        for (Class<?> c = type; c != null && found == null; c = c.getSuperclass()) {
            try {
                Field field = c.getDeclaredField(name);
                field.setAccessible(true);
                found = field;
            } catch (Exception ignored) {
                // not declared here, or not accessible
            }
        }
        if (found == null) unavailable(type, name);
        else fields.put(key, found);
        return found;
    }
}