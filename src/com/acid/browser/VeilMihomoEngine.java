package com.acid.browser;

import android.content.Context;
import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Lightweight On-Demand Mihomo Native Core Runtime Manager ({@code libmihomo.so}).
 *
 * <p>Design principles:
 * <ul>
 *   <li>Zero overhead for {@code direct} / plain {@code http://} / {@code socks5://} containers
 *       (Mihomo is never started unless a non-HTTP/SOCKS5 protocol node is active or probed);</li>
 *   <li>Writes minimal {@code config.yaml} ({@code log-level: silent}, {@code geodata-mode: false},
 *       {@code dns: {enable: false}}, {@code find-process-mode: off}) using {@code listeners:}
 *       bound strictly to {@code 127.0.0.1};</li>
 *   <li>Supports both a single resident active-node instance and ephemeral multi-port
 *       {@link BatchProbeSession} instances (1 process serving up to 24 nodes for probing);</li>
 *   <li>Always drains stdout/stderr asynchronously and forcibly reaps child processes on shutdown.</li>
 * </ul>
 */
public final class VeilMihomoEngine {

    private static final String TAG = "VeilMihomoEngine";
    public static final String LIB_NAME = "libmihomo.so";
    public static final int MAX_BATCH_NODES = 24;
    public static final int STARTUP_TIMEOUT_MS = 4_000;
    private static final AtomicInteger BATCH_SEQ = new AtomicInteger(1);

    public static final class BatchProbeSession implements AutoCloseable {
        private final Process process;
        private final File configFile;
        private final Map<String, Integer> nodePorts;
        private final Set<BatchProbeSession> registry;
        private volatile boolean closed = false;

        BatchProbeSession(
            Process process,
            File configFile,
            Map<String, Integer> nodePorts,
            Set<BatchProbeSession> registry
        ) {
            this.process = process;
            this.configFile = configFile;
            this.nodePorts = Collections.unmodifiableMap(new LinkedHashMap<String, Integer>(nodePorts));
            this.registry = registry;
        }

        public int getPortForNode(String nodeId) {
            if (closed || nodeId == null) return -1;
            Integer p = nodePorts.get(nodeId);
            return p != null ? p : -1;
        }

        public boolean isAlive() {
            return !closed && process != null && process.isAlive();
        }

        @Override
        public void close() {
            if (closed) return;
            closed = true;
            if (registry != null) {
                registry.remove(this);
            }
            terminateProcessQuietly(process);
            deleteFileQuietly(configFile);
        }
    }

    private final File mBinaryFile;
    private final File mWorkDir;
    private final File mHomeDir;
    private final Object mActiveLock = new Object();
    private final Set<BatchProbeSession> mActiveBatchSessions =
        Collections.newSetFromMap(new ConcurrentHashMap<BatchProbeSession, Boolean>());

    private volatile Process mActiveProcess = null;
    private volatile File mActiveConfigFile = null;
    private volatile int mActivePort = 0;
    private volatile String mActiveNodeId = "";
    private volatile String mActiveYamlSig = "";
    private volatile boolean mShutDown = false;

    public VeilMihomoEngine(Context context) {
        this(resolveNativeLibFile(context), resolveWorkDir(context));
    }

    /** Testable constructor accepting explicit binary and working directory paths. */
    public VeilMihomoEngine(File binaryFile, File workDir) {
        mBinaryFile = binaryFile;
        mWorkDir = workDir;
        mHomeDir = workDir != null ? new File(workDir, "home") : null;
    }

    private static File resolveNativeLibFile(Context context) {
        if (context == null) return null;
        try {
            String nativeDir = context.getApplicationInfo().nativeLibraryDir;
            if (nativeDir != null && !nativeDir.trim().isEmpty()) {
                return new File(nativeDir, LIB_NAME);
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static File resolveWorkDir(Context context) {
        if (context == null) return null;
        try {
            return new File(context.getApplicationContext().getFilesDir(), "mihomo");
        } catch (Throwable ignored) {
            return null;
        }
    }

    public boolean isBinaryAvailable() {
        if (mBinaryFile == null || !mBinaryFile.exists() || !mBinaryFile.isFile()) {
            return false;
        }
        if (!mBinaryFile.canExecute()) {
            try {
                mBinaryFile.setExecutable(true);
            } catch (Throwable ignored) {}
        }
        return mBinaryFile.canExecute();
    }

    public File getBinaryFile() {
        return mBinaryFile;
    }

    public int getActivePort() {
        return mActivePort;
    }

    public String getActiveNodeId() {
        return mActiveNodeId;
    }

    public boolean isActiveRunning() {
        Process p = mActiveProcess;
        return p != null && p.isAlive() && mActivePort > 0;
    }

    /**
     * Starts or reuses the resident Mihomo process for a single proxy node, returning the local
     * {@code 127.0.0.1} mixed proxy port. Stops Mihomo and returns {@code 0} if {@code node} is
     * null or directly supported by {@link VeilProxyTunnel}.
     */
    public int startOrUpdateActive(VeilProxySubscriptionManager.ProxyNode node) throws IOException {
        if (mShutDown) {
            throw new IOException("Mihomo engine is shut down");
        }
        if (node == null || node.isDirectTunnelSupported()) {
            stopActive();
            return 0;
        }
        if (!isBinaryAvailable()) {
            throw new IOException("Mihomo core binary unavailable ("
                + (mBinaryFile != null ? mBinaryFile.getAbsolutePath() : "null") + ")");
        }

        String yamlSig = node.id + ":" + (node.clashYamlBlock != null ? node.clashYamlBlock.hashCode() : 0);
        synchronized (mActiveLock) {
            if (mShutDown) {
                throw new IOException("Mihomo engine is shut down");
            }
            if (yamlSig.equals(mActiveYamlSig)
                && mActiveProcess != null
                && mActiveProcess.isAlive()
                && mActivePort > 0
                && isTcpConnectable(mActivePort, 250)) {
                return mActivePort;
            }

            stopActiveLocked();
            ensureDirs();

            int port = allocateFreePorts(1).get(0);
            File cfgFile = new File(mWorkDir, "active.yaml");
            String yaml = buildSingleConfigYaml(node, port);
            AcidIo.writeFileUtf8(cfgFile, yaml);

            Process proc = null;
            try {
                proc = launchMihomoProcess(cfgFile);
                List<String> logRing = startLogDrainThread(proc.getInputStream(), "mihomo-active");
                waitForPortReady(proc, port, STARTUP_TIMEOUT_MS, logRing);
                mActiveProcess = proc;
                mActiveConfigFile = cfgFile;
                mActivePort = port;
                mActiveNodeId = node.id;
                mActiveYamlSig = yamlSig;
                return port;
            } catch (Throwable t) {
                terminateProcessQuietly(proc);
                deleteFileQuietly(cfgFile);
                if (t instanceof IOException) throw (IOException) t;
                throw new IOException("Failed to start Mihomo: " + t.getMessage(), t);
            }
        }
    }

    public void stopActive() {
        synchronized (mActiveLock) {
            stopActiveLocked();
        }
    }

    private void stopActiveLocked() {
        Process p = mActiveProcess;
        File f = mActiveConfigFile;
        mActiveProcess = null;
        mActiveConfigFile = null;
        mActivePort = 0;
        mActiveNodeId = "";
        mActiveYamlSig = "";
        terminateProcessQuietly(p);
        deleteFileQuietly(f);
    }

    /**
     * Starts a single temporary Mihomo process mapping each node in {@code nodes} (up to
     * {@value #MAX_BATCH_NODES}) to its own ephemeral {@code 127.0.0.1} mixed port.
     */
    public BatchProbeSession startBatchProbeSession(List<VeilProxySubscriptionManager.ProxyNode> nodes)
        throws IOException {
        if (mShutDown) {
            throw new IOException("Mihomo engine is shut down");
        }
        if (nodes == null || nodes.isEmpty()) {
            throw new IllegalArgumentException("Batch probe node list is empty");
        }
        if (nodes.size() > MAX_BATCH_NODES) {
            throw new IllegalArgumentException("Batch probe exceeds max " + MAX_BATCH_NODES + " nodes");
        }
        if (!isBinaryAvailable()) {
            throw new IOException("Mihomo core binary unavailable");
        }
        ensureDirs();

        List<Integer> ports = allocateFreePorts(nodes.size());
        Map<String, Integer> portMap = new LinkedHashMap<String, Integer>(nodes.size());
        for (int i = 0; i < nodes.size(); i++) {
            portMap.put(nodes.get(i).id, ports.get(i));
        }

        int seq = BATCH_SEQ.getAndIncrement();
        File cfgFile = new File(mWorkDir, "batch_" + seq + ".yaml");
        String yaml = buildBatchConfigYaml(nodes, ports);
        AcidIo.writeFileUtf8(cfgFile, yaml);

        Process proc = null;
        try {
            proc = launchMihomoProcess(cfgFile);
            List<String> logRing = startLogDrainThread(proc.getInputStream(), "mihomo-batch-" + seq);
            waitForPortReady(proc, ports.get(0), STARTUP_TIMEOUT_MS, logRing);
            BatchProbeSession session = new BatchProbeSession(proc, cfgFile, portMap, mActiveBatchSessions);
            mActiveBatchSessions.add(session);
            return session;
        } catch (Throwable t) {
            terminateProcessQuietly(proc);
            deleteFileQuietly(cfgFile);
            if (t instanceof IOException) throw (IOException) t;
            throw new IOException("Failed to start batch Mihomo probe: " + t.getMessage(), t);
        }
    }

    public void destroy() {
        mShutDown = true;
        stopActive();
        for (BatchProbeSession s : new ArrayList<BatchProbeSession>(mActiveBatchSessions)) {
            try {
                s.close();
            } catch (Throwable ignored) {}
        }
        mActiveBatchSessions.clear();
    }

    public void shutdown() {
        destroy();
    }

    // ------------------------------------------------------------------ Config YAML Generation

    public static String buildSingleConfigYaml(VeilProxySubscriptionManager.ProxyNode node, int localPort) {
        if (node == null) throw new IllegalArgumentException("node must not be null");
        return buildBatchConfigYaml(Collections.singletonList(node), Collections.singletonList(localPort));
    }

    public static String buildBatchConfigYaml(
        List<VeilProxySubscriptionManager.ProxyNode> nodes,
        List<Integer> ports
    ) {
        if (nodes == null || ports == null || nodes.isEmpty() || nodes.size() != ports.size()) {
            throw new IllegalArgumentException("Nodes and ports must be non-empty and equal length");
        }
        StringBuilder sb = new StringBuilder(1024);
        sb.append("log-level: silent\n");
        sb.append("geodata-mode: false\n");
        sb.append("find-process-mode: off\n");
        sb.append("dns:\n");
        sb.append("  enable: false\n");

        sb.append("listeners:\n");
        for (int i = 0; i < nodes.size(); i++) {
            String internalName = "veil_n_" + i;
            int port = ports.get(i);
            sb.append("  - name: mixed-").append(i).append('\n');
            sb.append("    type: mixed\n");
            sb.append("    port: ").append(port).append('\n');
            sb.append("    listen: 127.0.0.1\n");
            sb.append("    proxy: ").append(VeilProxySubscriptionManager.yamlQuote(internalName)).append('\n');
        }

        sb.append("proxies:\n");
        for (int i = 0; i < nodes.size(); i++) {
            String internalName = "veil_n_" + i;
            VeilProxySubscriptionManager.ProxyNode n = nodes.get(i);
            String block = VeilProxySubscriptionManager.rewriteClashYamlName(n.clashYamlBlock, internalName);
            String trimmed = block.trim();
            if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
                sb.append("  - ").append(trimmed).append('\n');
            } else {
                String[] lines = trimmed.split("\\r?\\n");
                for (int l = 0; l < lines.length; l++) {
                    if (l == 0) {
                        sb.append("  - ").append(lines[l]).append('\n');
                    } else {
                        sb.append("    ").append(lines[l]).append('\n');
                    }
                }
            }
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------ Process & Socket Helpers

    private void ensureDirs() throws IOException {
        if (mWorkDir == null || mHomeDir == null) {
            throw new IOException("Mihomo working directory unavailable");
        }
        if (!mWorkDir.exists() && !mWorkDir.mkdirs()) {
            throw new IOException("Cannot create mihomo work dir: " + mWorkDir);
        }
        if (!mHomeDir.exists() && !mHomeDir.mkdirs()) {
            throw new IOException("Cannot create mihomo home dir: " + mHomeDir);
        }
    }

    private Process launchMihomoProcess(File configFile) throws IOException {
        ProcessBuilder pb = new ProcessBuilder(
            mBinaryFile.getAbsolutePath(),
            "-d", mHomeDir.getAbsolutePath(),
            "-f", configFile.getAbsolutePath()
        );
        pb.directory(mWorkDir);
        pb.redirectErrorStream(true);
        Map<String, String> env = pb.environment();
        env.put("HOME", mHomeDir.getAbsolutePath());
        env.put("SAFE_PATHS", mWorkDir.getAbsolutePath());
        return pb.start();
    }

    private static List<String> startLogDrainThread(final InputStream in, String threadName) {
        final List<String> ring = Collections.synchronizedList(new ArrayList<String>(32));
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try (BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        synchronized (ring) {
                            if (ring.size() >= 32) ring.remove(0);
                            ring.add(line);
                        }
                    }
                } catch (Throwable ignored) {}
            }
        }, threadName);
        t.setDaemon(true);
        t.start();
        return ring;
    }

    private static void waitForPortReady(
        Process proc,
        int port,
        int timeoutMs,
        List<String> logRing
    ) throws IOException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (!proc.isAlive()) {
                int code = proc.exitValue();
                throw new IOException("Mihomo exited prematurely (code=" + code + "): " + formatLogs(logRing));
            }
            if (isTcpConnectable(port, 150)) {
                return;
            }
            try {
                Thread.sleep(50L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted waiting for Mihomo startup");
            }
        }
        throw new IOException("Mihomo listener 127.0.0.1:" + port + " ready timeout (" + timeoutMs + "ms) " + formatLogs(logRing));
    }

    private static String formatLogs(List<String> logRing) {
        if (logRing == null) return "";
        synchronized (logRing) {
            if (logRing.isEmpty()) return "";
            StringBuilder sb = new StringBuilder("[");
            int start = Math.max(0, logRing.size() - 5);
            for (int i = start; i < logRing.size(); i++) {
                if (i > start) sb.append(" | ");
                sb.append(logRing.get(i));
            }
            sb.append(']');
            return sb.toString();
        }
    }

    private static boolean isTcpConnectable(int port, int timeoutMs) {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress("127.0.0.1", port), timeoutMs);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static List<Integer> allocateFreePorts(int count) throws IOException {
        List<ServerSocket> sockets = new ArrayList<ServerSocket>(count);
        List<Integer> ports = new ArrayList<Integer>(count);
        InetAddress loopback = InetAddress.getByAddress(new byte[] { 127, 0, 0, 1 });
        try {
            for (int i = 0; i < count; i++) {
                ServerSocket ss = new ServerSocket(0, 1, loopback);
                sockets.add(ss);
                ports.add(ss.getLocalPort());
            }
            return ports;
        } finally {
            for (ServerSocket ss : sockets) {
                try { ss.close(); } catch (Throwable ignored) {}
            }
        }
    }

    private static void terminateProcessQuietly(Process proc) {
        if (proc == null) return;
        try {
            proc.destroy();
            if (proc.isAlive()) {
                proc.destroyForcibly();
            }
        } catch (Throwable t) {
            Log.w(TAG, "Failed terminating Mihomo process", t);
        }
    }

    private static void deleteFileQuietly(File f) {
        if (f == null) return;
        try {
            if (f.exists()) f.delete();
        } catch (Throwable ignored) {}
    }
}
