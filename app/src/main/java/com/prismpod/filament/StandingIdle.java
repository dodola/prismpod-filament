package com.prismpod.filament;

import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.EnumMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/** Coordinates the standing idle, short idle actions, and touch reactions on one rig. */
final class StandingIdle {
    private static final String TAG = "PrismFilament";
    private static final String DIRECTORY = "motions/animate-idle/";
    private static final String ACTION_DIRECTORY = "motions/animate-companion/";
    private static final String REST_DIRECTORY = "motions/animate-rest/";
    private static final String LEDGE_DIRECTORY = "motions/animate-ledge/";
    private static final String LOCOMOTION_DIRECTORY = "motions/locomotion-ex/";
    private static final float MIN_HOLD_SECONDS = 45f;
    private static final float MAX_HOLD_SECONDS = 90f;
    private static final float MIN_MICRO_SECONDS = 19.56f;
    private static final float MAX_MICRO_SECONDS = 30.2f;
    private static final float SLEEP_AFTER_SECONDS = 300f;
    private static final float CROSS_FADE_SECONDS = .35f;

    enum Role {
        BASE(true), MICRO(false), HEAD(false), BODY(false), SLEEP(true), SEAT(true), CROUCH(true), FLOOR(true);

        final boolean loops;

        Role(boolean loops) {
            this.loops = loops;
        }

        boolean isPosture() {
            return this == SLEEP || this == SEAT || this == CROUCH || this == FLOOR;
        }
    }

    @FunctionalInterface
    interface ResourceReader {
        ByteBuffer read(String path) throws IOException;
    }

    record Clip(String name, String file, int weight, VrmaMotion motion) {}
    private record Choice(Clip clip, VrmaMotion.Bound pose) {}

    private final Map<Role, List<Choice>> choices;
    private final Random random = new Random();
    private final Deque<Choice> recentBase = new ArrayDeque<>(2);
    private final Deque<Choice> recentMicro = new ArrayDeque<>(3);
    private Choice base;
    private Choice current;
    private Choice outgoing;
    private Role role = Role.BASE;
    private Role outgoingRole;
    private Role reaction;
    private boolean booth;
    private boolean observing;
    private Role posture;
    private boolean automaticSleep;
    private Choice lastReaction;
    private float basePosition;
    private float position;
    private float outgoingPosition;
    private float fadeAge;
    private float remaining;
    private float microRemaining;
    private float quietSeconds;

    static List<Clip> load(ResourceReader reader) {
        List<Clip> clips = new ArrayList<>();
        try {
            ByteBuffer catalog = reader.read(DIRECTORY + "catalog.json");
            JSONArray entries = new JSONObject(StandardCharsets.UTF_8.decode(catalog).toString())
                    .getJSONArray("clips");
            for (int index = 0; index < entries.length(); index++) {
                JSONObject entry = entries.getJSONObject(index);
                String file = entry.getString("file");
                int weight = entry.getInt("weight");
                if (weight <= 0 || !file.matches("[a-z0-9_]+\\.vrma")) continue;
                try {
                    VrmaMotion motion = VrmaMotion.parse(reader.read(DIRECTORY + file));
                    clips.add(new Clip(entry.getString("name"), file, weight, motion));
                } catch (IOException invalidClip) {
                    Log.w(TAG, "Could not read standing idle asset " + file, invalidClip);
                }
            }
        } catch (IOException | JSONException error) {
            Log.w(TAG, "Could not read standing idle catalog", error);
        }
        return clips;
    }

    static Map<Role, List<Clip>> loadActions(ResourceReader reader) {
        Map<Role, List<Clip>> clips = new EnumMap<>(Role.class);
        readActions(reader, clips, ACTION_DIRECTORY);
        readActions(reader, clips, REST_DIRECTORY);
        readActions(reader, clips, LEDGE_DIRECTORY);
        readActions(reader, clips, LOCOMOTION_DIRECTORY);
        return clips;
    }

    private static void readActions(ResourceReader reader, Map<Role, List<Clip>> clips, String directory) {
        try {
            ByteBuffer catalog = reader.read(directory + "catalog.json");
            JSONArray entries = new JSONObject(StandardCharsets.UTF_8.decode(catalog).toString())
                    .getJSONArray("clips");
            for (int index = 0; index < entries.length(); index++) {
                JSONObject entry = entries.getJSONObject(index);
                String file = entry.getString("file");
                if (!file.matches("[a-z0-9_]+\\.vrma")) continue;
                try {
                    VrmaMotion motion = VrmaMotion.parse(reader.read(directory + file));
                    JSONObject weights = entry.getJSONObject("weights");
                    for (Role role : Role.values()) {
                        int weight = weights.optInt(role.name());
                        if (role != Role.BASE && weight > 0) {
                            clips.computeIfAbsent(role, key -> new ArrayList<>())
                                    .add(new Clip(entry.getString("name"), file, weight, motion));
                        }
                    }
                } catch (IOException invalidClip) {
                    Log.w(TAG, "Could not read companion action " + file, invalidClip);
                }
            }
        } catch (IOException | JSONException error) {
            Log.w(TAG, "Could not read companion action catalog " + directory, error);
        }
    }

    static StandingIdle bind(List<Clip> clips, VrmaMotion.Rig rig) {
        return bind(clips, Collections.emptyMap(), rig);
    }

    static StandingIdle bind(List<Clip> base, Map<Role, List<Clip>> actions, VrmaMotion.Rig rig) {
        if (rig == null) return null;
        Map<Role, List<Choice>> choices = new EnumMap<>(Role.class);
        Map<VrmaMotion, VrmaMotion.Bound> poses = new IdentityHashMap<>();
        for (Role role : Role.values()) {
            List<Choice> pool = new ArrayList<>();
            List<Clip> clips = role == Role.BASE ? base : actions.getOrDefault(role, Collections.emptyList());
            for (Clip clip : clips) {
                try {
                    VrmaMotion.Bound pose = poses.get(clip.motion);
                    if (pose == null) {
                        pose = role == Role.CROUCH || role == Role.FLOOR
                                ? rig.bindGroundedPose(clip.motion, role == Role.FLOOR)
                                : rig.bind(clip.motion, role == Role.SEAT);
                        poses.put(clip.motion, pose);
                    }
                    pool.add(new Choice(clip, pose));
                } catch (IOException incompatibleRig) {
                    Log.d(TAG, "No matching idle bones for " + clip.file);
                }
            }
            choices.put(role, pool);
        }
        return choices.get(Role.BASE).isEmpty() ? null : new StandingIdle(choices);
    }

    private StandingIdle(Map<Role, List<Choice>> choices) {
        this.choices = choices;
        selectBase();
        current = base;
        resetMicro();
    }

    boolean react(Role target) {
        if (target != Role.HEAD && target != Role.BODY) return false;
        if (posture != null) {
            wake();
            return true;
        }
        if (resting() || choices.get(target).isEmpty()
                || reaction != null || role == Role.HEAD || role == Role.BODY) {
            return false;
        }
        quietSeconds = 0f;
        reaction = target;
        return true;
    }

    boolean canSleep() {
        return canPose(Role.SLEEP);
    }

    Role selectedPosture() {
        return posture;
    }

    boolean canPose(Role target) {
        return booth && target != null && target.isPosture() && !choices.get(target).isEmpty();
    }

    boolean sleeping() {
        return role == Role.SLEEP;
    }

    boolean reclining() {
        return sleeping() || role == Role.FLOOR;
    }

    boolean reacting() {
        return role == Role.HEAD || role == Role.BODY;
    }

    boolean selectPosture(Role target) {
        if (target == null) {
            if (posture == null) return false;
            wake();
            return true;
        }
        if (!canPose(target)) return false;
        posture = target;
        automaticSleep = false;
        reaction = null;
        return true;
    }

    private boolean resting() {
        return role.isPosture();
    }

    float postureWeight(Role target) {
        if (role == target) return outgoing == null ? 1f : Math.min(1f, fadeAge / CROSS_FADE_SECONDS);
        if (outgoing == null || outgoingRole != target) return 0f;
        return Math.max(0f, 1f - fadeAge / CROSS_FADE_SECONDS);
    }

    void setBooth(boolean enabled) {
        booth = enabled;
        if (!enabled) wake();
    }

    void setObserving(boolean present) {
        observing = present;
        if (present) {
            quietSeconds = 0f;
            if (automaticSleep) wake();
        }
    }

    private void wake() {
        posture = null;
        automaticSleep = false;
        quietSeconds = 0f;
        resetMicro();
    }

    void apply(float elapsed) {
        position = advance(current, role, position, elapsed);
        if (canSleep() && !observing && posture == null) quietSeconds += elapsed;
        if (role == Role.BASE) {
            basePosition = position;
            remaining -= elapsed;
            microRemaining -= elapsed;
        }
        if (outgoing != null) {
            outgoingPosition = advance(outgoing, outgoingRole, outgoingPosition, elapsed);
            fadeAge += elapsed;
            if (fadeAge >= CROSS_FADE_SECONDS) outgoing = null;
        }
        if (elapsed > 0f && outgoing == null) updateAction();

        if (outgoing == null) {
            current.pose.apply(position);
        } else {
            current.pose.applyCrossFade(outgoing.pose, outgoingPosition, position,
                    Math.min(1f, fadeAge / CROSS_FADE_SECONDS));
        }
    }

    void applyFrom(VrmaMotion.PoseSnapshot previous, float amount) {
        current.pose.applyFrom(previous, position, amount);
    }

    private void updateAction() {
        if (posture != null) {
            if (role != posture) {
                transition(pick(posture, Collections.emptyList()), posture, 0f);
            }
            return;
        }
        if (resting()) {
            Log.i(TAG, "Native companion return: " + role + " -> " + base.clip.file);
            transition(base, Role.BASE, basePosition);
            return;
        }
        if (reaction != null) {
            Role selectedRole = reaction;
            reaction = null;
            List<Choice> exclusions = lastReaction == null
                    ? Collections.singletonList(current) : Arrays.asList(current, lastReaction);
            Choice selected = pick(selectedRole, exclusions);
            lastReaction = selected;
            resetMicro();
            transition(selected, selectedRole, 0f);
            return;
        }
        if (role != Role.BASE) {
            if (position >= current.pose.duration()) {
                Log.i(TAG, "Native companion return: " + role + " -> " + base.clip.file);
                transition(base, Role.BASE, basePosition);
            }
            return;
        }
        if (quietSeconds >= SLEEP_AFTER_SECONDS && canSleep() && !observing) {
            posture = Role.SLEEP;
            automaticSleep = true;
            transition(pick(Role.SLEEP, Collections.emptyList()), Role.SLEEP, 0f);
        } else if (remaining <= 0f && choices.get(Role.BASE).size() > 1) {
            selectBase();
            transition(base, Role.BASE, 0f);
        } else if (microRemaining <= 0f && !choices.get(Role.MICRO).isEmpty()) {
            Choice micro = pick(Role.MICRO, recentMicro);
            remember(recentMicro, micro, 3);
            resetMicro();
            transition(micro, Role.MICRO, 0f);
        }
    }

    void releasePose() {
        current.pose.restore();
        current = base;
        role = Role.BASE;
        position = basePosition;
        outgoing = null;
        reaction = null;
        wake();
    }

    private void transition(Choice next, Role nextRole, float nextPosition) {
        outgoing = current.pose == next.pose ? null : current;
        outgoingRole = role;
        outgoingPosition = position;
        fadeAge = 0f;
        current = next;
        role = nextRole;
        position = nextPosition;
        if (nextRole != Role.BASE) {
            Log.i(TAG, "Native companion action: " + nextRole + " " + next.clip.file);
        }
    }

    private void selectBase() {
        base = pick(Role.BASE, recentBase);
        remember(recentBase, base, 2);
        basePosition = 0f;
        remaining = MIN_HOLD_SECONDS + random.nextFloat() * (MAX_HOLD_SECONDS - MIN_HOLD_SECONDS);
        Clip clip = base.clip;
        Log.i(TAG, "Native default idle: " + clip.file + " (" + clip.name + ")"
                + ", pool=" + choices.get(Role.BASE).size() + ", rotation=" + Math.round(remaining) + "s");
    }

    private Choice pick(Role role, Iterable<Choice> excluded) {
        List<Choice> pool = choices.get(role);
        List<Choice> eligible = new ArrayList<>(pool);
        for (Choice choice : excluded) {
            if (eligible.size() <= 1) break;
            eligible.removeIf(candidate -> candidate.pose == choice.pose);
        }
        int total = 0;
        for (Choice choice : eligible) total += choice.clip.weight;
        int pick = random.nextInt(total);
        for (Choice choice : eligible) {
            pick -= choice.clip.weight;
            if (pick < 0) return choice;
        }
        throw new IllegalStateException("Companion action pool has no positive weights");
    }

    private void resetMicro() {
        microRemaining = MIN_MICRO_SECONDS + random.nextFloat() * (MAX_MICRO_SECONDS - MIN_MICRO_SECONDS);
    }

    private static void remember(Deque<Choice> recent, Choice choice, int count) {
        if (recent.size() >= count) recent.removeLast();
        recent.addFirst(choice);
    }

    private static float advance(Choice choice, Role role, float start, float elapsed) {
        float duration = choice.pose.duration();
        if (duration <= 0f) return 0f;
        float next = start + elapsed;
        return role.loops ? next % duration : Math.min(next, duration);
    }
}
