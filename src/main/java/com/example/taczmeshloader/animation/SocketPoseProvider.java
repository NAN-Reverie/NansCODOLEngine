/*
 * Ported from TML-Fork-1.21.1 (GPL-3.0) with credit to VellEagle and TML-Fork authors.
 * Adapted for [NCE] Nan's CODOL Engine (GPL-3.0).
 */
package com.example.taczmeshloader.animation;

import org.joml.Matrix4f;
import org.joml.Matrix4fc;

import javax.annotation.Nullable;
import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Multi-consumer, zero-allocation bone/socket pose registry for a model instance.
 *
 * <p>Allows independent subsystems (VFX emitters, Charms, Beams, Muzzles, Lasers,
 * legacy {@code setFxCaptureBones}) to register the bone names they need captured
 * without overwriting one another, while reusing preallocated {@link Matrix4f} slots
 * during per-frame hierarchy traversal.</p>
 */
public class SocketPoseProvider {

    private static final class PoseSlot {
        final Matrix4f matrix = new Matrix4f();
        final Matrix4f readCopy = new Matrix4f();
        volatile boolean capturedThisFrame = false;

        void resetForFrame() {
            capturedThisFrame = false;
        }
    }

    private final Map<Object, Set<String>> consumerBones = new LinkedHashMap<>();
    private final ConcurrentHashMap<String, PoseSlot> slotsByName = new ConcurrentHashMap<>();
    private final Deque<PoseSlot> slotPool = new ArrayDeque<>();
    private final AtomicLong version = new AtomicLong(0L);

    private volatile Set<String> allCapturedBonesView = Collections.emptySet();
    private volatile PoseSlot[] slotSnapshot = new PoseSlot[0];

    public synchronized void registerCaptureBones(Object consumerKey, @Nullable Collection<String> boneNames) {
        Objects.requireNonNull(consumerKey, "consumerKey must not be null");
        if (boneNames == null || boneNames.isEmpty()) {
            unregisterConsumer(consumerKey);
            return;
        }

        Set<String> existing = consumerBones.get(consumerKey);
        if (existing != null && matchesExistingSet(existing, boneNames)) {
            return;
        }

        Set<String> cleaned = new LinkedHashSet<>(boneNames.size());
        for (String name : boneNames) {
            if (name != null && !name.isEmpty()) {
                cleaned.add(name);
            }
        }
        if (cleaned.isEmpty()) {
            unregisterConsumer(consumerKey);
            return;
        }
        if (cleaned.equals(existing)) {
            return;
        }

        consumerBones.put(consumerKey, cleaned);
        rebuildMergedStateLocked();
    }

    public synchronized void unregisterConsumer(Object consumerKey) {
        if (consumerKey == null) return;
        if (consumerBones.remove(consumerKey) != null) {
            rebuildMergedStateLocked();
        }
    }

    public Set<String> allCapturedBones() {
        return allCapturedBonesView;
    }

    public long getVersion() {
        return version.get();
    }

    public boolean hasCaptureBones() {
        return !allCapturedBonesView.isEmpty();
    }

    public boolean isCaptureBone(@Nullable String name) {
        return name != null && !name.isEmpty() && allCapturedBonesView.contains(name);
    }

    public void beginFrame() {
        PoseSlot[] slots = this.slotSnapshot;
        for (int i = 0; i < slots.length; i++) {
            slots[i].resetForFrame();
        }
    }

    public void captureBone(@Nullable String name, @Nullable Matrix4f pose) {
        captureBone(name, (Matrix4fc) pose);
    }

    public void captureBone(@Nullable String name, @Nullable Matrix4fc pose) {
        if (name == null || name.isEmpty() || pose == null) return;
        PoseSlot slot = slotsByName.get(name);
        if (slot == null) {
            slot = getOrCreateAdHocSlot(name);
        }
        slot.matrix.set(pose);
        slot.capturedThisFrame = true;
    }

    @Nullable
    public Matrix4f getCapturedPose(@Nullable String name) {
        if (name == null || name.isEmpty()) return null;
        PoseSlot slot = slotsByName.get(name);
        if (slot == null || !slot.capturedThisFrame) return null;
        slot.readCopy.set(slot.matrix);
        return slot.readCopy;
    }

    public boolean copyCapturedPose(@Nullable String name, Matrix4f destination) {
        if (name == null || name.isEmpty() || destination == null) return false;
        PoseSlot slot = slotsByName.get(name);
        if (slot == null || !slot.capturedThisFrame) return false;
        destination.set(slot.matrix);
        return true;
    }

    public boolean hasCapturedPose(@Nullable String name) {
        if (name == null || name.isEmpty()) return false;
        PoseSlot slot = slotsByName.get(name);
        return slot != null && slot.capturedThisFrame;
    }

    public synchronized void clear() {
        if (consumerBones.isEmpty() && slotsByName.isEmpty()) return;
        consumerBones.clear();
        for (PoseSlot slot : slotsByName.values()) {
            slot.resetForFrame();
            slotPool.push(slot);
        }
        slotsByName.clear();
        allCapturedBonesView = Collections.emptySet();
        slotSnapshot = new PoseSlot[0];
        version.incrementAndGet();
    }

    private synchronized PoseSlot getOrCreateAdHocSlot(String name) {
        PoseSlot slot = slotsByName.get(name);
        if (slot != null) return slot;
        slot = slotPool.isEmpty() ? new PoseSlot() : slotPool.pop();
        slot.resetForFrame();
        slotsByName.put(name, slot);
        refreshSlotSnapshotLocked();
        return slot;
    }

    private void rebuildMergedStateLocked() {
        Set<String> merged = new LinkedHashSet<>();
        for (Set<String> set : consumerBones.values()) {
            merged.addAll(set);
        }
        allCapturedBonesView = merged.isEmpty()
                ? Collections.emptySet()
                : Collections.unmodifiableSet(merged);

        var it = slotsByName.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, PoseSlot> entry = it.next();
            if (!merged.contains(entry.getKey())) {
                entry.getValue().resetForFrame();
                slotPool.push(entry.getValue());
                it.remove();
            }
        }
        for (String bone : merged) {
            if (!slotsByName.containsKey(bone)) {
                PoseSlot recycled = slotPool.isEmpty() ? new PoseSlot() : slotPool.pop();
                recycled.resetForFrame();
                slotsByName.put(bone, recycled);
            }
        }
        refreshSlotSnapshotLocked();
        version.incrementAndGet();
    }

    private void refreshSlotSnapshotLocked() {
        slotSnapshot = slotsByName.values().toArray(new PoseSlot[0]);
    }

    private static boolean matchesExistingSet(Set<String> existing, Collection<String> incoming) {
        if (incoming instanceof Set<?>) {
            if (incoming.size() != existing.size()) return false;
            for (String s : incoming) {
                if (s == null || s.isEmpty() || !existing.contains(s)) return false;
            }
            return true;
        }
        if (incoming instanceof List<String> list && list.size() == existing.size() && list.size() <= 16) {
            for (int i = 0; i < list.size(); i++) {
                String s = list.get(i);
                if (s == null || s.isEmpty() || !existing.contains(s)) return false;
                for (int j = i + 1; j < list.size(); j++) {
                    if (s.equals(list.get(j))) return false;
                }
            }
            return true;
        }
        return false;
    }
}
