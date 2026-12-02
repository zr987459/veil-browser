package com.acid.browser;

import android.content.Context;
import android.util.Log;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.net.URLEncoder;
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
    public static final int MAX_DELAY_BATCH_NODES = 32;
    public static final int STARTUP_TIMEOUT_MS = 4_000;
    public static final int MULTI_CONTAINER_PORT_BASE = 28101;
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

    /**
     * Ephemeral Mihomo session exposing only a single {@code external-controller} HTTP port
     * (zero {@code listeners} overhead) for native {@code /proxies/<name>/delay} latency checks.
     */
    public static final class BatchDelaySession implements AutoCloseable {
        private final Process process;
        private final File configFile;
        private final int ctrlPort;
        private final Map<String, String> nodeNames;
        private final Set<BatchDelaySession> registry;
        private volatile boolean closed = false;

        BatchDelaySession(
            Process process,
            File configFile,
            int ctrlPort,
            Map<String, String> nodeNames,
            Set<BatchDelaySession> registry
        ) {
            this.process = process;
            this.configFile = configFile;
            this.ctrlPort = ctrlPort;
            this.nodeNames = Collections.unmodifiableMap(new LinkedHashMap<String, String>(nodeNames));
            this.registry = registry;
        }

        public int getCtrlPort() {
            return ctrlPort;
        }

        public boolean isAlive() {
            return !closed && process != null && process.isAlive();
        }

        public long queryDelayMs(String nodeId, String testUrl, int timeoutMs) {
            if (closed || nodeId == null || !isAlive()) {
                return VeilProxySubscriptionManager.LATENCY_FAILED;
            }
            String proxyName = nodeNames.get(nodeId);
            if (proxyName == null || proxyName.isEmpty()) {
                return VeilProxySubscriptionManager.LATENCY_FAILED;
            }
            int effectiveTimeout = Math.max(500, timeoutMs);
            String urlToTest = (testUrl == null || testUrl.trim().isEmpty())
                ? "http://cp.cloudflare.com/generate_204"
                : testUrl.trim();
            HttpURLConnection conn = null;
            try {
                String encodedName = URLEncoder.encode(proxyName, "UTF-8").replace("+", "%20");
                String encodedUrl = URLEncoder.encode(urlToTest, "UTF-8");
                String reqUrl = "http://127.0.0.1:" + ctrlPort + "/proxies/" + encodedName
                    + "/delay?timeout=" + effectiveTimeout + "&url=" + encodedUrl;
                conn = (HttpURLConnection) new URL(reqUrl).openConnection(Proxy.NO_PROXY);
                conn.setConnectTimeout(1_500);
                conn.setReadTimeout(effectiveTimeout + 1_500);
                conn.setInstanceFollowRedirects(false);
                conn.setUseCaches(false);
                conn.setRequestMethod("GET");
                conn.setRequestProperty("Connection", "close");

                int code = conn.getResponseCode();
                String body = readSmallStreamUtf8(code >= 400 ? conn.getErrorStream() : conn.getInputStream());
                if (code >= 200 && code < 300 && !body.isEmpty()) {
                    JSONObject obj = new JSONObject(body);
                    if (obj.has("delay")) {
                        int delay = obj.optInt("delay", -1);
                        if (delay > 0) return delay;
                        if (delay == 0) return 1L;
                    }
                }
            } catch (Throwable ignored) {
            } finally {
                if (conn != null) {
                    try { conn.disconnect(); } catch (Throwable ignored) {}
                }
            }
            return VeilProxySubscriptionManager.LATENCY_FAILED;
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
    private final Set<BatchDelaySession> mActiveDelaySessions =
        Collections.newSetFromMap(new ConcurrentHashMap<BatchDelaySession, Boolean>());

    private volatile Process mActiveProcess = null;
    private volatile File mActiveConfigFile = null;
    private volatile int mActivePort = 0;
    private volatile String mActiveNodeId = "";
    private volatile String mActiveYamlSig = "";

    private final Object mMultiLock = new Object();
    private volatile Process mMultiProcess = null;
    private volatile File mMultiConfigFile = null;
    private volatile String mMultiYamlSig = "";
    private volatile Map<String, Integer> mMultiPorts = Collections.emptyMap();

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

    /**
     * Starts a temporary Mihomo process with a single {@code external-controller} port
     * (no {@code listeners}) for fast native batch delay probing of up to {@value #MAX_DELAY_BATCH_NODES} nodes.
     */
    public BatchDelaySession startBatchDelaySession(List<VeilProxySubscriptionManager.ProxyNode> nodes)
        throws IOException {
        if (mShutDown) {
            throw new IOException("Mihomo engine is shut down");
        }
        if (nodes == null || nodes.isEmpty()) {
            throw new IllegalArgumentException("Batch delay node list is empty");
        }
        if (nodes.size() > MAX_DELAY_BATCH_NODES) {
            throw new IllegalArgumentException("Batch delay exceeds max " + MAX_DELAY_BATCH_NODES + " nodes");
        }
        if (!isBinaryAvailable()) {
            throw new IOException("Mihomo core binary unavailable");
        }
        ensureDirs();

        int ctrlPort = allocateFreePorts(1).get(0);
        Map<String, String> nodeNames = new LinkedHashMap<String, String>(nodes.size());
        for (int i = 0; i < nodes.size(); i++) {
            nodeNames.put(nodes.get(i).id, "veil_n_" + i);
        }

        int seq = BATCH_SEQ.getAndIncrement();
        File cfgFile = new File(mWorkDir, "delay_" + seq + ".yaml");
        String yaml = buildBatchDelayConfigYaml(nodes, ctrlPort);
        AcidIo.writeFileUtf8(cfgFile, yaml);

        Process proc = null;
        try {
            proc = launchMihomoProcess(cfgFile);
            List<String> logRing = startLogDrainThread(proc.getInputStream(), "mihomo-delay-" + seq);
            waitForPortReady(proc, ctrlPort, STARTUP_TIMEOUT_MS, logRing);
            BatchDelaySession session = new BatchDelaySession(proc, cfgFile, ctrlPort, nodeNames, mActiveDelaySessions);
            mActiveDelaySessions.add(session);
            return session;
        } catch (Throwable t) {
            terminateProcessQuietly(proc);
            deleteFileQuietly(cfgFile);
            if (t instanceof IOException) throw (IOException) t;
            throw new IOException("Failed to start batch Mihomo delay session: " + t.getMessage(), t);
        }
    }

    /**
     * Starts or updates a single Mihomo process exposing one dedicated {@code 127.0.0.1} mixed
     * listener port per container ({@code 28101}, {@code 28102}, ...) so every Gecko container can
     * run a completely different proxy protocol simultaneously in parallel.
     *
     * <p>Null entries (direct containers) are skipped and occupy zero listener ports.
     */
    public Map<String, Integer> startMultiContainerRouting(
        Map<String, VeilProxySubscriptionManager.ProxyNode> containerNodes
    ) throws IOException {
        if (mShutDown) {
            throw new IOException("Mihomo engine is shut down");
        }
        Map<String, VeilProxySubscriptionManager.ProxyNode> effective =
            new LinkedHashMap<String, VeilProxySubscriptionManager.ProxyNode>();
        if (containerNodes != null) {
            for (Map.Entry<String, VeilProxySubscriptionManager.ProxyNode> entry : containerNodes.entrySet()) {
                String cid = entry.getKey();
                VeilProxySubscriptionManager.ProxyNode node = entry.getValue();
                if (cid == null || cid.trim().isEmpty() || node == null) continue;
                if (node.clashYamlBlock == null || node.clashYamlBlock.trim().isEmpty()) continue;
                effective.put(cid.trim(), node);
            }
        }
        if (effective.isEmpty()) {
            stopMultiContainerRouting();
            return Collections.emptyMap();
        }
        if (!isBinaryAvailable()) {
            throw new IOException("Mihomo core binary unavailable ("
                + (mBinaryFile != null ? mBinaryFile.getAbsolutePath() : "null") + ")");
        }

        StringBuilder sigSb = new StringBuilder();
        for (Map.Entry<String, VeilProxySubscriptionManager.ProxyNode> e : effective.entrySet()) {
            VeilProxySubscriptionManager.ProxyNode n = e.getValue();
            sigSb.append(e.getKey()).append('=')
                .append(n.id).append(':')
                .append(n.clashYamlBlock != null ? n.clashYamlBlock.hashCode() : 0)
                .append(';');
        }
        String sig = sigSb.toString();

        synchronized (mMultiLock) {
            if (mShutDown) {
                throw new IOException("Mihomo engine is shut down");
            }
            if (sig.equals(mMultiYamlSig)
                && mMultiProcess != null
                && mMultiProcess.isAlive()
                && !mMultiPorts.isEmpty()) {
                Integer firstPort = mMultiPorts.values().iterator().next();
                if (firstPort != null && isTcpConnectable(firstPort, 250)) {
                    return mMultiPorts;
                }
            }

            stopMultiContainerRoutingLocked();
            ensureDirs();

            List<Map.Entry<String, VeilProxySubscriptionManager.ProxyNode>> entries =
                new ArrayList<Map.Entry<String, VeilProxySubscriptionManager.ProxyNode>>(effective.entrySet());

            try {
                return startMultiContainerEntriesLocked(entries);
            } catch (IOException fullErr) {
                if (mShutDown || entries.size() <= 1) {
                    throw fullErr;
                }
                Log.w(TAG, "Multi-container Mihomo startup failed for batch of "
                    + entries.size() + "; isolating broken nodes", fullErr);
                List<Map.Entry<String, VeilProxySubscriptionManager.ProxyNode>> healthy =
                    collectHealthyMultiEntries(entries);
                if (healthy.isEmpty() || mShutDown) {
                    throw fullErr;
                }
                return startMultiContainerEntriesLocked(healthy);
            }
        }
    }

    private Map<String, Integer> startMultiContainerEntriesLocked(
        List<Map.Entry<String, VeilProxySubscriptionManager.ProxyNode>> entries
    ) throws IOException {
        Map<String, VeilProxySubscriptionManager.ProxyNode> subset =
            new LinkedHashMap<String, VeilProxySubscriptionManager.ProxyNode>(entries.size());
        for (Map.Entry<String, VeilProxySubscriptionManager.ProxyNode> e : entries) {
            subset.put(e.getKey(), e.getValue());
        }
        List<Integer> ports = allocatePreferredPorts(subset.size(), MULTI_CONTAINER_PORT_BASE);
        Map<String, Integer> portMap = new LinkedHashMap<String, Integer>(subset.size());
        int idx = 0;
        for (String cid : subset.keySet()) {
            portMap.put(cid, ports.get(idx++));
        }

        StringBuilder sigSb = new StringBuilder();
        for (Map.Entry<String, VeilProxySubscriptionManager.ProxyNode> e : subset.entrySet()) {
            VeilProxySubscriptionManager.ProxyNode n = e.getValue();
            sigSb.append(e.getKey()).append('=')
                .append(n.id).append(':')
                .append(n.clashYamlBlock != null ? n.clashYamlBlock.hashCode() : 0)
                .append(';');
        }

        File cfgFile = new File(mWorkDir, "multi_containers.yaml");
        String yaml = buildMultiContainerConfigYaml(subset, portMap);
        AcidIo.writeFileUtf8(cfgFile, yaml);

        Process proc = null;
        try {
            proc = launchMihomoProcess(cfgFile);
            List<String> logRing = startLogDrainThread(proc.getInputStream(), "mihomo-multi");
            waitForPortReady(proc, ports.get(0), STARTUP_TIMEOUT_MS, logRing);
            for (int i = 1; i < ports.size(); i++) {
                waitForPortReady(proc, ports.get(i), 1500, logRing);
            }
            mMultiProcess = proc;
            mMultiConfigFile = cfgFile;
            mMultiYamlSig = sigSb.toString();
            mMultiPorts = Collections.unmodifiableMap(portMap);
            return mMultiPorts;
        } catch (Throwable t) {
            terminateProcessQuietly(proc);
            deleteFileQuietly(cfgFile);
            if (t instanceof IOException) throw (IOException) t;
            throw new IOException("Failed to start multi-container Mihomo: " + t.getMessage(), t);
        }
    }

    private List<Map.Entry<String, VeilProxySubscriptionManager.ProxyNode>> collectHealthyMultiEntries(
        List<Map.Entry<String, VeilProxySubscriptionManager.ProxyNode>> entries
    ) {
        if (entries == null || entries.isEmpty() || mShutDown) {
            return Collections.emptyList();
        }
        if (canStartMultiSubset(entries)) {
            return new ArrayList<Map.Entry<String, VeilProxySubscriptionManager.ProxyNode>>(entries);
        }
        if (entries.size() == 1) {
            Log.w(TAG, "Excluding broken node for container: " + entries.get(0).getKey());
            return Collections.emptyList();
        }
        int mid = entries.size() / 2;
        List<Map.Entry<String, VeilProxySubscriptionManager.ProxyNode>> out =
            new ArrayList<Map.Entry<String, VeilProxySubscriptionManager.ProxyNode>>();
        out.addAll(collectHealthyMultiEntries(entries.subList(0, mid)));
        out.addAll(collectHealthyMultiEntries(entries.subList(mid, entries.size())));
        return out;
    }

    private boolean canStartMultiSubset(List<Map.Entry<String, VeilProxySubscriptionManager.ProxyNode>> entries) {
        if (mShutDown || entries == null || entries.isEmpty()) return false;
        Map<String, VeilProxySubscriptionManager.ProxyNode> subset =
            new LinkedHashMap<String, VeilProxySubscriptionManager.ProxyNode>(entries.size());
        for (Map.Entry<String, VeilProxySubscriptionManager.ProxyNode> e : entries) {
            subset.put(e.getKey(), e.getValue());
        }
        File probeCfg = new File(mWorkDir, "multi_probe_" + BATCH_SEQ.getAndIncrement() + ".yaml");
        Process proc = null;
        try {
            List<Integer> ports = allocateFreePorts(subset.size());
            Map<String, Integer> portMap = new LinkedHashMap<String, Integer>(subset.size());
            int idx = 0;
            for (String cid : subset.keySet()) {
                portMap.put(cid, ports.get(idx++));
            }
            AcidIo.writeFileUtf8(probeCfg, buildMultiContainerConfigYaml(subset, portMap));
            proc = launchMihomoProcess(probeCfg);
            List<String> logRing = startLogDrainThread(proc.getInputStream(), "mihomo-multi-probe");
            waitForPortReady(proc, ports.get(0), STARTUP_TIMEOUT_MS, logRing);
            for (int i = 1; i < ports.size(); i++) {
                waitForPortReady(proc, ports.get(i), 1000, logRing);
            }
            return true;
        } catch (Throwable ignored) {
            return false;
        } finally {
            terminateProcessQuietly(proc);
            deleteFileQuietly(probeCfg);
        }
    }

    public Map<String, Integer> getMultiContainerPorts() {
        return mMultiPorts;
    }

    public boolean isMultiContainerRunning() {
        Process p = mMultiProcess;
        return p != null && p.isAlive() && !mMultiPorts.isEmpty();
    }

    public void stopMultiContainerRouting() {
        synchronized (mMultiLock) {
            stopMultiContainerRoutingLocked();
        }
    }

    private void stopMultiContainerRoutingLocked() {
        Process p = mMultiProcess;
        File f = mMultiConfigFile;
        mMultiProcess = null;
        mMultiConfigFile = null;
        mMultiYamlSig = "";
        mMultiPorts = Collections.emptyMap();
        terminateProcessQuietly(p);
        deleteFileQuietly(f);
    }

    public void destroy() {
        mShutDown = true;
        stopActive();
        stopMultiContainerRouting();
        for (BatchProbeSession s : new ArrayList<BatchProbeSession>(mActiveBatchSessions)) {
            try {
                s.close();
            } catch (Throwable ignored) {}
        }
        mActiveBatchSessions.clear();
        for (BatchDelaySession s : new ArrayList<BatchDelaySession>(mActiveDelaySessions)) {
            try {
                s.close();
            } catch (Throwable ignored) {}
        }
        mActiveDelaySessions.clear();
    }

    public void shutdown() {
        destroy();
    }

    // ------------------------------------------------------------------ Config YAML Generation

    /**
     * Writes pure-IP non-root built-in DNS settings required on Android (which lacks
     * {@code /etc/resolv.conf}) without configuring any {@code listen:} port.
     */
    public static void appendAndroidDnsConfig(StringBuilder sb) {
        sb.append("ipv6: false\n");
        sb.append("unified-delay: true\n");
        sb.append("tcp-concurrent: true\n");
        sb.append("dns:\n");
        sb.append("  enable: true\n");
        sb.append("  ipv6: false\n");
        sb.append("  enhanced-mode: normal\n");
        sb.append("  default-nameserver:\n");
        sb.append("    - 223.5.5.5\n");
        sb.append("    - 119.29.29.29\n");
        sb.append("    - 8.8.8.8\n");
        sb.append("    - 1.1.1.1\n");
        sb.append("  proxy-server-nameserver:\n");
        sb.append("    - 223.5.5.5\n");
        sb.append("    - 119.29.29.29\n");
        sb.append("    - 180.76.76.76\n");
        sb.append("  nameserver:\n");
        sb.append("    - 223.5.5.5\n");
        sb.append("    - 119.29.29.29\n");
        sb.append("    - 8.8.8.8\n");
        sb.append("    - 1.1.1.1\n");
    }

    private static void appendProxyEntryYaml(
        StringBuilder sb,
        VeilProxySubscriptionManager.ProxyNode n,
        String internalName
    ) {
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
        appendAndroidDnsConfig(sb);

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
            appendProxyEntryYaml(sb, nodes.get(i), "veil_n_" + i);
        }
        return sb.toString();
    }

    /**
     * Generates a lightweight Mihomo YAML config with only {@code external-controller} (no
     * {@code listeners}) for fast native {@code /proxies/<name>/delay} latency measurement.
     */
    public static String buildBatchDelayConfigYaml(
        List<VeilProxySubscriptionManager.ProxyNode> nodes,
        int ctrlPort
    ) {
        if (nodes == null || nodes.isEmpty()) {
            throw new IllegalArgumentException("Nodes must not be empty");
        }
        if (ctrlPort <= 0 || ctrlPort > 65535) {
            throw new IllegalArgumentException("Invalid controller port: " + ctrlPort);
        }
        StringBuilder sb = new StringBuilder(1024);
        sb.append("log-level: silent\n");
        sb.append("geodata-mode: false\n");
        sb.append("find-process-mode: off\n");
        appendAndroidDnsConfig(sb);
        sb.append("external-controller: 127.0.0.1:").append(ctrlPort).append('\n');

        sb.append("proxies:\n");
        for (int i = 0; i < nodes.size(); i++) {
            appendProxyEntryYaml(sb, nodes.get(i), "veil_n_" + i);
        }
        return sb.toString();
    }

    /**
     * Generates a single Mihomo YAML config where every bound container receives its own
     * dedicated {@code 127.0.0.1:<port>} mixed listener routed to its own named proxy.
     */
    public static String buildMultiContainerConfigYaml(
        Map<String, VeilProxySubscriptionManager.ProxyNode> containerNodes,
        Map<String, Integer> containerPorts
    ) {
        if (containerNodes == null || containerNodes.isEmpty()) {
            throw new IllegalArgumentException("containerNodes must not be empty");
        }
        StringBuilder sb = new StringBuilder(1024);
        sb.append("log-level: silent\n");
        sb.append("geodata-mode: false\n");
        sb.append("find-process-mode: off\n");
        appendAndroidDnsConfig(sb);

        List<Map.Entry<String, VeilProxySubscriptionManager.ProxyNode>> entries =
            new ArrayList<Map.Entry<String, VeilProxySubscriptionManager.ProxyNode>>();
        for (Map.Entry<String, VeilProxySubscriptionManager.ProxyNode> e : containerNodes.entrySet()) {
            if (e.getKey() != null && !e.getKey().trim().isEmpty() && e.getValue() != null) {
                entries.add(e);
            }
        }
        if (entries.isEmpty()) {
            throw new IllegalArgumentException("No valid bound containers in containerNodes");
        }

        sb.append("listeners:\n");
        for (int i = 0; i < entries.size(); i++) {
            String cid = entries.get(i).getKey().trim();
            String safeCid = cid.replaceAll("[^a-zA-Z0-9_-]", "_");
            String internalProxyName = "veil_c_" + safeCid + "_" + i;
            Integer assigned = containerPorts != null ? containerPorts.get(cid) : null;
            int port = (assigned != null && assigned > 0) ? assigned : (MULTI_CONTAINER_PORT_BASE + i);
            sb.append("  - name: veil-listener-").append(safeCid).append('-').append(i).append('\n');
            sb.append("    type: mixed\n");
            sb.append("    port: ").append(port).append('\n');
            sb.append("    listen: 127.0.0.1\n");
            sb.append("    proxy: ").append(VeilProxySubscriptionManager.yamlQuote(internalProxyName)).append('\n');
        }

        sb.append("proxies:\n");
        for (int i = 0; i < entries.size(); i++) {
            String cid = entries.get(i).getKey().trim();
            String safeCid = cid.replaceAll("[^a-zA-Z0-9_-]", "_");
            String internalProxyName = "veil_c_" + safeCid + "_" + i;
            appendProxyEntryYaml(sb, entries.get(i).getValue(), internalProxyName);
        }
        return sb.toString();
    }

    public static List<Integer> allocatePreferredPorts(int count, int preferredStartPort) throws IOException {
        List<Integer> ports = new ArrayList<Integer>(count);
        List<ServerSocket> held = new ArrayList<ServerSocket>(count);
        InetAddress loopback = InetAddress.getByAddress(new byte[] { 127, 0, 0, 1 });
        try {
            int candidate = preferredStartPort;
            for (int i = 0; i < count; i++) {
                ServerSocket bound = null;
                for (int probe = 0; probe < 50; probe++) {
                    int p = candidate + probe;
                    if (p <= 1024 || p > 65535) continue;
                    try {
                        bound = new ServerSocket(p, 1, loopback);
                        candidate = p + 1;
                        break;
                    } catch (IOException ignored) {
                        bound = null;
                    }
                }
                if (bound == null) {
                    bound = new ServerSocket(0, 1, loopback);
                }
                held.add(bound);
                ports.add(bound.getLocalPort());
            }
            return ports;
        } finally {
            for (ServerSocket ss : held) {
                try { ss.close(); } catch (Throwable ignored) {}
            }
        }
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

    private static String readSmallStreamUtf8(InputStream in) {
        if (in == null) return "";
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream(256);
            byte[] buf = new byte[512];
            int total = 0;
            int n;
            while (total < 16 * 1024 && (n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
                total += n;
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } catch (Throwable ignored) {
            return "";
        } finally {
            try { in.close(); } catch (Throwable ignored) {}
        }
    }
}
