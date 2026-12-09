package com.prismpod.filament;

import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/** Keeps the avatar's dance on the music clock and changes steps at phrase boundaries. */
final class MusicDance {
    private static final String TAG = "PrismFilament";
    private static final String DIRECTORY = "motions/animate-dance/";
    private static final int PHRASE_BEATS = 16;
    private static final float TRANSITION_SECONDS = .35f;

    record Clip(String name, VrmaMotion motion, int[] cycleBeats,
                float lowSpeed, float highSpeed, float energy, boolean softenSeam) {}

    private record Phrase(Clip clip, int cycleBeats, int number, double startBeat) {
        float timeAt(double beat) {
            double offset = Math.max(0d, beat - startBeat) % cycleBeats;
            return (float) (offset * clip.motion.duration() / cycleBeats);
        }
    }

    private List<Clip> library = List.of();
    private final Map<Clip, VrmaMotion.Bound> bindings = new IdentityHashMap<>();
    private VrmaMotion.Rig rig;
    private boolean bound;
    private BoothMusic.Beat clock;
    private int song = -1;
    private double lastBeat;
    private Phrase phrase;
    private Clip older;
    private VrmaMotion.Bound pose;
    private VrmaMotion.PoseSnapshot transition;
    private float transitionAge;

    static List<Clip> load(StandingIdle.ResourceReader reader) {
        List<Clip> clips = new ArrayList<>();
        try {
            String catalog = StandardCharsets.UTF_8.decode(reader.read(DIRECTORY + "catalog.json")).toString();
            JSONArray entries = new JSONObject(catalog).getJSONArray("clips");
            for (int i = 0; i < entries.length(); i++) {
                JSONObject entry = entries.getJSONObject(i);
                String file = entry.getString("file");
                if (!file.matches("[a-z0-9_]+\\.vrma")) continue;
                try {
                    VrmaMotion motion = VrmaMotion.parse(reader.read(DIRECTORY + file));
                    if (motion.duration() < .2f) continue;
                    JSONObject profile = entry.getJSONObject("musicProfile");
                    JSONArray candidates = profile.getJSONArray("bpmCandidates");
                    int[] beats = new int[candidates.length()];
                    for (int j = 0; j < beats.length; j++) {
                        beats[j] = beatsIn(motion.duration() * candidates.getDouble(j) / 60d);
                    }
                    JSONArray stretch = profile.getJSONArray("stretchRange");
                    clips.add(new Clip(entry.getString("name"), motion, beats,
                            (float) stretch.getDouble(0), (float) stretch.getDouble(1),
                            (float) profile.getDouble("energy"), profile.getDouble("seamMaxDeg") > 12d));
                } catch (IOException | JSONException invalid) {
                    Log.w(TAG, "Could not load dance clip " + file, invalid);
                }
            }
        } catch (IOException | JSONException invalid) {
            Log.w(TAG, "Could not load the dance catalog", invalid);
        }
        return List.copyOf(clips);
    }

    void setLibrary(List<Clip> clips) {
        library = clips;
        bound = false;
    }

    void setRig(VrmaMotion.Rig rig) {
        this.rig = rig;
        bindings.clear();
        bound = false;
        pose = null;
        transition = null;
    }

    void sync(BoothMusic.Beat beat) {
        clock = beat;
    }

    boolean active(boolean reduced) {
        return clock != null && rig != null && !reduced && !library.isEmpty() && (!bound || !bindings.isEmpty());
    }

    void releasePose() {
        if (pose != null) pose.restore();
        pose = null;
        transition = null;
    }

    boolean apply(float delta, boolean reduced, StandingIdle idle) {
        if (!active(reduced)) return applyRelease(delta, reduced, idle);
        if (!bound) bindClips();
        if (bindings.isEmpty()) return false;

        double measuredBeat = Math.max(0d, clock.positionAt(System.nanoTime()));
        boolean restarted = song != clock.song() || measuredBeat < lastBeat - .75d;
        if (restarted) {
            song = clock.song();
            lastBeat = measuredBeat;
            phrase = null;
            older = null;
        }
        // A fresh MediaPlayer sample can land just behind the most recent prediction.
        double beat = Math.max(measuredBeat, lastBeat);
        lastBeat = beat;
        int number = (int) (beat / PHRASE_BEATS);
        boolean changed = false;
        if (phrase == null || number != phrase.number || !bindings.containsKey(phrase.clip)) {
            Phrase previous = phrase;
            phrase = choose(number, clock.beatsPerSecond(), clock.energy());
            changed = previous == null || previous.clip != phrase.clip || previous.cycleBeats != phrase.cycleBeats;
            if (!changed) phrase = new Phrase(phrase.clip, phrase.cycleBeats, number, previous.startBeat);
            if (previous != null) older = previous.clip;
        }
        if (pose == null || changed) {
            transition = rig.capturePose();
            transitionAge = 0f;
            if (pose == null && idle != null) idle.releasePose();
            pose = bindings.get(phrase.clip);
            Log.i(TAG, "Native music dance: " + phrase.clip.name + ", phrase=" + number
                    + ", cycleBeats=" + phrase.cycleBeats + ", beat=" + beat
                    + ", bpm=" + Math.round(clock.beatsPerSecond() * 60f) + ", energy=" + clock.energy());
        }

        float seconds = phrase.timeAt(beat);
        if (transition != null) {
            VrmaMotion.PoseSnapshot previous = transition;
            pose.applyFrom(previous, seconds, advanceFade(delta));
        } else if (phrase.clip.softenSeam && seconds > pose.duration() - .28f) {
            float seam = (seconds - pose.duration() + .28f) / .28f;
            pose.applyCrossFade(pose, seconds, 0f, ease(seam));
        } else {
            pose.apply(seconds);
        }
        return true;
    }

    private void bindClips() {
        bound = true;
        bindings.clear();
        for (Clip clip : library) {
            try {
                bindings.put(clip, rig.bind(clip.motion, true));
            } catch (IOException invalid) {
                Log.w(TAG, "Could not retarget dance " + clip.name, invalid);
            }
        }
    }

    private Phrase choose(int number, float rate, float energy) {
        Clip winner = null;
        int winnerBeats = 1;
        double winnerScore = Double.POSITIVE_INFINITY;
        Clip recent = phrase == null ? null : phrase.clip;
        for (Clip clip : library) {
            if (!bindings.containsKey(clip)) continue;
            double naturalBeats = clip.motion.duration() * (double) rate;
            double variety = clip == recent ? .56d : clip == older ? .27d : 0d;
            double cost = variety + .58d * Math.abs(energy - clip.energy);
            // Prefer the clip's authored beat candidates. A whole-beat cycle remains available
            // for songs outside those tempos, without stretching a clip to half or double speed.
            int closest = beatsIn(naturalBeats);
            int bestBeats = closest;
            double bestTiming = timing(clip, naturalBeats / closest) + .10d;
            for (int beats : clip.cycleBeats) {
                double candidate = timing(clip, naturalBeats / beats);
                if (candidate < bestTiming) {
                    bestBeats = beats;
                    bestTiming = candidate;
                }
            }
            if (cost + bestTiming < winnerScore) {
                winner = clip;
                winnerBeats = bestBeats;
                winnerScore = cost + bestTiming;
            }
        }
        return new Phrase(winner, winnerBeats, number, (double) number * PHRASE_BEATS);
    }

    private static double timing(Clip clip, double speed) {
        double outside = Math.max(0d, Math.max(clip.lowSpeed - speed, speed - clip.highSpeed));
        return Math.abs(Math.log(speed)) + 3.5d * outside;
    }

    private static int beatsIn(double beats) {
        return (int) Math.max(1L, Math.round(beats));
    }

    private boolean applyRelease(float delta, boolean reduced, StandingIdle idle) {
        if (pose != null) {
            transition = idle != null && !reduced ? rig.capturePose() : null;
            transitionAge = 0f;
            pose.restore();
            pose = null;
            Log.i(TAG, "Native music dance released to idle at beat=" + lastBeat);
        }
        if (transition == null || idle == null || reduced) {
            transition = null;
            return false;
        }
        VrmaMotion.PoseSnapshot previous = transition;
        idle.applyFrom(previous, advanceFade(delta));
        return true;
    }

    private float advanceFade(float delta) {
        transitionAge += delta;
        float fraction = Math.min(1f, transitionAge / TRANSITION_SECONDS);
        if (fraction >= 1f) transition = null;
        return ease(fraction);
    }

    private static float ease(float fraction) {
        return fraction * fraction * (3f - 2f * fraction);
    }
}
