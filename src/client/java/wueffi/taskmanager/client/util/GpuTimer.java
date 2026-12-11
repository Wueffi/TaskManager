package wueffi.taskmanager.client.util;

import org.lwjgl.opengl.ARBTimerQuery;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL15;
import org.lwjgl.vulkan.VK12;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.commands.GpuFence;
import com.mojang.renderpearl.api.commands.GpuQueryPool;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;

import wueffi.taskmanager.client.RenderPhaseProfiler;
import wueffi.taskmanager.client.mixin.FrontendGpuDeviceAccessor;
import wueffi.taskmanager.client.mixin.VulkanCommandEncoderAccessor;

import java.util.*;
import java.util.function.Consumer;

/** Render-thread-only, nonblocking timestamp pool. */
public class GpuTimer {
    static final int MAX_INTERVALS = 2048;
    interface Backend {
        boolean supported();
        int create();
        void stamp(int id);
        boolean available(int id);
        long read(int id);
        void delete(int id);
        default boolean recyclesIds() { return true; }
        default void dispose() {}
    }

    private static final class VulkanBackend implements Backend {
        private static final int POOL_SIZE = 256;
        private static final int MAX_POOLS = 128;
        private static final class Pool {
            final GpuQueryPool pool;
            GpuFence fence;
            long submit;
            int used, live;
            Pool(GpuQueryPool pool) { this.pool = pool; }
        }
        private record Slot(Pool pool, int index) {}
        private final List<Pool> pools = new ArrayList<>();
        private final Map<Integer, Slot> slots = new HashMap<>();
        private Pool current;
        private int nextId = 1;

        public boolean supported() { return RenderSystem.tryGetDevice() != null; }
        public int create() {
            int id = nextId++;
            if (nextId <= 0) nextId = 1;
            return id;
        }
        private static VulkanCommandEncoder encoder() {
            var device = (FrontendGpuDeviceAccessor) RenderSystem.getDevice();
            return ((VulkanDevice) device.taskmanager$getBackend()).createCommandEncoder();
        }
        private Pool poolFor(VulkanCommandEncoder encoder) {
            long submit = ((VulkanCommandEncoderAccessor) encoder).taskmanager$getCurrentSubmitIndex();
            if (current != null && current.submit == submit && current.used < POOL_SIZE) return current;
            Pool next = null;
            for (Pool p : pools) {
                if (p != current && p.live == 0 && (p.fence == null || p.fence.awaitCompletion(0L))) { next = p; break; }
            }
            if (next == null) {
                if (pools.size() >= MAX_POOLS) throw new IllegalStateException("all timestamp pools in flight");
                next = new Pool(RenderSystem.getDevice().createTimestampQueryPool(POOL_SIZE));
                pools.add(next);
            }
            if (next.fence != null) next.fence.close();
            next.fence = encoder.createFence();
            next.submit = submit; next.used = 0;
            return current = next;
        }
        public void stamp(int id) {
            if (slots.containsKey(id)) throw new IllegalStateException("timestamp already written");
            VulkanCommandEncoder encoder = encoder();
            Pool p = poolFor(encoder);
            int index = p.used;
            RenderSystem.getDevice().createCommandEncoder().writeTimestamp(p.pool, index);
            p.used++; p.live++;
            slots.put(id, new Slot(p, index));
        }
        public boolean available(int id) {
            Slot s = slots.get(id);
            return s != null && s.pool.pool.getValue(s.index).isPresent();
        }
        public long read(int id) {
            Slot s = slots.get(id);
            if (s == null) throw new IllegalStateException("timestamp never written");
            long ticks = s.pool.pool.getValue(s.index).orElseThrow();
            double period = RenderSystem.getDevice().getDeviceInfo().timestampPeriod();
            return (long) (ticks * period);
        }
        public void delete(int id) {
            Slot s = slots.remove(id);

            if (s != null) s.pool.live--;
        }
        public boolean recyclesIds() { return false; }
        public void dispose() {
            for (Pool p : pools) {
                if (p.fence != null) {
                    p.fence.awaitCompletion(GpuFence.NO_TIMEOUT);
                    p.fence.close();
                    p.fence = null;
                }
                p.pool.close();
            }
            pools.clear(); slots.clear(); current = null;
        }
    }

    private static Backend GL_BACKEND = new Backend() {
        public boolean supported() { return GL.getCapabilities().GL_ARB_timer_query || GL.getCapabilities().OpenGL33; }
        public int create() { return GL15.glGenQueries(); }
        public void stamp(int id) { ARBTimerQuery.glQueryCounter(id, ARBTimerQuery.GL_TIMESTAMP); }
        public boolean available(int id) { return GL15.glGetQueryObjecti(id, GL15.GL_QUERY_RESULT_AVAILABLE) != 0; }
        public long read(int id) { return ARBTimerQuery.glGetQueryObjectui64(id, GL15.GL_QUERY_RESULT); }
        public void delete(int id) {
            com.mojang.blaze3d.systems.RenderSystem.assertOnRenderThread();
            GL15.glDeleteQueries(id);
        }
    };
    private static Backend VK_BACKEND = new VulkanBackend();

    private static Backend selected;
    private static Backend current() {
        if (selected == null) {
            var device = RenderSystem.tryGetDevice();
            if (device == null)
                return GL_BACKEND;
            selected = device instanceof FrontendGpuDeviceAccessor a
                    && a.taskmanager$getBackend() instanceof VulkanDevice ? VK_BACKEND : GL_BACKEND;
        }
        return selected;
    }

    private static Backend backend = new Backend() {
        public boolean supported() { return current().supported(); }
        public int create() { return current().create(); }
        public void stamp(int id) { current().stamp(id); }
        public boolean available(int id) { return current().available(id); }
        public long read(int id) { return current().read(id); }
        public void delete(int id) { current().delete(id); }
        public boolean recyclesIds() { return current().recyclesIds(); }
        public void dispose() {
            if (selected != null) selected.dispose();
            selected = null;
        }
    };

    private static final Deque<Integer> freeQueries = new ArrayDeque<>();
    private static final Set<Integer> allocated = new HashSet<>();
    private static final Deque<ActiveQuery> pending = new ArrayDeque<>();
    private static final Deque<ActiveQuery> activeStack = new ArrayDeque<>();
    private static long frame, session = System.currentTimeMillis(), drops;
    private static int outstanding;

    public record Result(long session, long frame, long inclusiveNanos, long exclusiveNanos, String status) {}
    public interface Scope extends AutoCloseable {
        @Override void close();
        default void abort() { close(); }
    }
    private static final Scope EMPTY = () -> {};
    static final class ActiveQuery {
        final String phase;
        final int startQueryId, endQueryId;
        final List<ActiveQuery> children = new ArrayList<>();
        final long frameId = frame, sessionId = session;
        Consumer<Result> sink;
        long inclusiveNanos = -1L;
        boolean closed;
        ActiveQuery(String phase, int startQueryId, int endQueryId) {
            this.phase = phase; this.startQueryId = startQueryId; this.endQueryId = endQueryId;
        }
    }
    public static boolean isSupported() {
        try { return backend.supported(); } catch (RuntimeException e) { return false; }
    }
    public static long frameId() { return frame; }
    public static long sessionId() { return session; }
    public static long droppedSamples() { return drops; }
    public static void nextFrame() {
        // A renderer exception must not leave an open query attached to the next frame.
        while (!activeStack.isEmpty()) abandon(activeStack.removeLast(), "aborted");
        frame++;
        collectResults();
    }
    public static void begin(String phase) { start(phase, null); }
    public static Scope beginScope(String phase, Consumer<Result> sink) {
        ActiveQuery q = start(phase, sink);
        return q == null ? EMPTY : new Scope() {
            public void close() { GpuTimer.close(q); }
            public void abort() {
                if (q.closed || !activeStack.contains(q)) return;
                while (activeStack.peekLast() != q) abandon(activeStack.removeLast(), "aborted");
                activeStack.removeLast(); abandon(q, "aborted");
            }
        };
    }
    private static ActiveQuery start(String phase, Consumer<Result> sink) {
        String failure = !isSupported() ? "unsupported" : outstanding >= MAX_INTERVALS ? "dropped" : null;
        if (failure != null) {
            if (failure.equals("dropped")) drops++;
            if (sink != null) sink.accept(new Result(session, frame, 0, 0, failure));
            // Legacy callers pair by name; a skipped nested begin must not close its parent.
            return skipped(phase, sink);
        }
        int start = 0, end = 0;
        try {
            start = acquireQuery(); end = acquireQuery();
            backend.stamp(start);
            ActiveQuery q = new ActiveQuery(phase, start, end);
            q.sink = sink;
            // Measured shader intervals must not subtract time from the independent mod-attribution tree.
            for (Iterator<ActiveQuery> it = activeStack.descendingIterator(); it.hasNext();) {
                ActiveQuery parent = it.next();
                if ((parent.sink == null) == (sink == null) && parent.startQueryId != 0) {
                    parent.children.add(q); break;
                }
            }
            activeStack.addLast(q);
            outstanding++;
            return q;
        } catch (RuntimeException e) {
            releaseQuery(start); releaseQuery(end);
            if (sink != null) sink.accept(new Result(session, frame, 0, 0, "unavailable"));
            return skipped(phase, sink);
        }
    }
    private static ActiveQuery skipped(String phase, Consumer<Result> sink) {
        if (sink != null) return null;
        ActiveQuery skipped = new ActiveQuery(phase, 0, 0);
        activeStack.addLast(skipped);
        return skipped;
    }
    public static void end(String phase) {
        ActiveQuery match = null;
        for (Iterator<ActiveQuery> it = activeStack.descendingIterator(); it.hasNext();) {
            ActiveQuery q = it.next();
            if (q.phase.equals(phase)) { match = q; break; }
        }
        if (match != null) close(match);
    }
    private static void close(ActiveQuery q) {
        if (q.closed || !activeStack.contains(q)) return;
        while (activeStack.peekLast() != q) abandon(activeStack.removeLast(), "aborted");
        activeStack.removeLast();
        q.closed = true;
        if (q.startQueryId == 0) return;
        try {
            backend.stamp(q.endQueryId);
            pending.addLast(q);
        } catch (RuntimeException e) { abandon(q, "unavailable"); }
    }
    private static void abandon(ActiveQuery q, String status) {
        q.closed = true;
        q.inclusiveNanos = 0;
        if (q.startQueryId == 0) return;
        releaseQuery(q.startQueryId); releaseQuery(q.endQueryId); outstanding--;
        if (q.sink != null) q.sink.accept(new Result(q.sessionId, q.frameId, 0, 0, status));
    }
    public static void collectResults() {
        // Children are enqueued before parents; never read GL_QUERY_RESULT until both are ready.
        while (!pending.isEmpty()) {
            ActiveQuery q = pending.peekFirst();
            try {
                if (!backend.available(q.startQueryId) || !backend.available(q.endQueryId)) return;
                long start = backend.read(q.startQueryId), end = backend.read(q.endQueryId);
                pending.removeFirst();
                releaseQuery(q.startQueryId); releaseQuery(q.endQueryId); outstanding--;
                q.inclusiveNanos = Math.max(0, end - start);
                if (q.sink != null) {
                    q.sink.accept(new Result(q.sessionId, q.frameId, q.inclusiveNanos, exclusiveNanos(q), end >= start ? "completed" : "unavailable"));
                } else if (end >= start && q.sessionId == session) {
                    RenderPhaseProfiler profiler = RenderPhaseProfiler.getInstance();
                    if (q.phase.equals("frame.total")) profiler.recordGpuFrameResult(q.inclusiveNanos);
                    else profiler.recordGpuResult(q.phase, exclusiveNanos(q));
                }
            } catch (RuntimeException e) {
                if (pending.peekFirst() == q) { pending.removeFirst(); abandon(q, "unavailable"); }
                else throw e;
            }
        }
    }
    public static long readQuery64(int id) { return backend.available(id) ? backend.read(id) : -1; }
    private static int acquireQuery() {
        Integer id = freeQueries.pollFirst();
        if (id != null) return id;
        int created = backend.create(); allocated.add(created); return created;
    }
    private static void releaseQuery(int id) {
        if (id == 0) return;
        if (backend.recyclesIds()) { freeQueries.addLast(id); return; }
        allocated.remove(id); backend.delete(id);
    }
    static long exclusiveNanos(ActiveQuery q) {
        return Math.max(0L, q.inclusiveNanos - q.children.stream().mapToLong(c -> Math.max(0, c.inclusiveNanos)).sum());
    }
    /** Must run before the GL context is destroyed, on its owning thread. */
    public static void reset() {
        while (!activeStack.isEmpty()) abandon(activeStack.removeLast(), "cancelled");
        while (!pending.isEmpty()) abandon(pending.removeFirst(), "cancelled");
        for (int id : allocated) backend.delete(id);
        allocated.clear(); freeQueries.clear(); outstanding = 0;
        session++;
    }

    public static void dispose() {
        reset();
        backend.dispose();
    }
    static Backend backendForTests(Backend value) { reset(); Backend previous = backend; backend = value; return previous; }
}
