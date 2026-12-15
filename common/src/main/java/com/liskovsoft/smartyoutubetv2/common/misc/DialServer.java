package com.liskovsoft.smartyoutubetv2.common.misc;

import android.content.Context;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import com.liskovsoft.mediaserviceinterfaces.RemoteControlService;
import com.liskovsoft.sharedutils.helpers.MessageHelpers;
import com.liskovsoft.sharedutils.mylogger.Log;
import com.liskovsoft.smartyoutubetv2.common.R;
import com.liskovsoft.smartyoutubetv2.common.app.models.playback.ui.OptionItem;
import com.liskovsoft.smartyoutubetv2.common.app.models.playback.ui.UiOptionItem;
import com.liskovsoft.smartyoutubetv2.common.app.presenters.AppDialogPresenter;
import com.liskovsoft.smartyoutubetv2.common.prefs.RemoteControlData;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.UnsupportedEncodingException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Minimal DIAL server (http://www.dial-multiscreen.org) that makes the app show up in the cast dialog of
 * YouTube senders on the same network, the way smart TVs do.
 *
 * <p>The sender finds us with an SSDP M-SEARCH for {@link #DIAL_ST}, reads the device description
 * (which carries the {@code Application-URL} header) and the state of the "YouTube" app, and launches it with
 * {@code POST /apps/YouTube} and a body of {@code pairingCode=...&theme=cl&dialLaunch=watch|browse}.
 * We register that pairing code for our lounge screen, after which the sender controls us through the lounge
 * session the app already listens to for "Link with TV code".
 */
public class DialServer {
    private static final String TAG = DialServer.class.getSimpleName();
    private static final String SSDP_ADDRESS = "239.255.255.250";
    private static final int SSDP_PORT = 1900;
    private static final String DIAL_ST = "urn:dial-multiscreen-org:service:dial:1";
    private static final String APP_NAME = "YouTube";
    private static final int HTTP_PORT = 8090;
    private static final int MAX_BODY_SIZE = 16 * 1024;
    private static final long PAIRING_INTERVAL_MS = 10_000;
    private static final long REQUEST_DEADLINE_MS = 15_000;
    private static final long RETRY_MS = 10_000;
    private static final long NETWORK_CHECK_MS = 30_000;
    private static final int MAX_LINE_LENGTH = 8 * 1024;
    private static final int MAX_HEADERS = 64;
    private static DialServer sInstance;

    private final Context mContext;
    private final String mUdn;
    private final String mFriendlyName;
    private final RemoteControlService mRemoteControlService;
    private final ExecutorService mClientPool = new ThreadPoolExecutor(2, 4, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(8));
    private final Map<String, Long> mLastPairingMs = new HashMap<>(); // SmartFin: per-device pairing throttle
    private final Runnable mOnLaunch;
    private WifiManager.MulticastLock mMulticastLock;
    private Thread mHttpThread;
    private Thread mSsdpThread;
    private volatile MulticastSocket mSsdpSocket;
    private volatile ServerSocket mHttpSocket; // SmartFin: written by the HTTP thread, closed by stop()
    private volatile boolean mRunning;
    private volatile boolean mAppRunning;

    public interface Factory {
        DialServer create();
    }

    public DialServer(Context context, String udn, String friendlyName, RemoteControlService remoteControlService, Runnable onLaunch) {
        mContext = context.getApplicationContext();
        mUdn = udn;
        mFriendlyName = friendlyName;
        mRemoteControlService = remoteControlService;
        mOnLaunch = onLaunch;
    }

    public static synchronized void startStop(boolean enable, Factory factory) {
        if (enable && sInstance == null) {
            sInstance = factory.create();
            sInstance.start();
        } else if (!enable && sInstance != null) {
            sInstance.stop();
            sInstance = null;
        }
    }

    private void start() {
        mRunning = true;

        WifiManager wifiManager = (WifiManager) mContext.getSystemService(Context.WIFI_SERVICE);
        if (wifiManager != null) {
            mMulticastLock = wifiManager.createMulticastLock(TAG);
            mMulticastLock.setReferenceCounted(false);
            mMulticastLock.acquire();
        }

        mHttpThread = new Thread(this::runHttp, "DialHttp");
        mHttpThread.setDaemon(true);
        mHttpThread.start();

        mSsdpThread = new Thread(this::runSsdp, "DialSsdp");
        mSsdpThread.setDaemon(true);
        mSsdpThread.start();
    }

    private void stop() {
        mRunning = false;
        mClientPool.shutdownNow();
        mHttpThread.interrupt(); // SmartFin: may be waiting for the next try
        mSsdpThread.interrupt();
        closeQuietly(mSsdpSocket);
        if (mHttpSocket != null) {
            try {
                mHttpSocket.close();
            } catch (IOException ignored) {
            }
        }
        if (mMulticastLock != null && mMulticastLock.isHeld()) {
            mMulticastLock.release();
        }
    }

    // SSDP

    /**
     * SmartFin: the server used to give up after the first network error (e.g. Wi-Fi isn't connected yet after boot), and phones
     * couldn't find the TV until a restart. Now both loops open their socket again.
     */
    private void runSsdp() {
        while (mRunning) {
            String ip = getLocalIp();

            if (ip != null) {
                try {
                    listenSsdp(ip);
                } catch (IOException e) {
                    if (mRunning) {
                        Log.e(TAG, "SSDP error: %s", e.getMessage());
                    }
                } finally {
                    closeQuietly(mSsdpSocket);
                }
            }

            sleepBeforeRetry();
        }
    }

    /**
     * Returns when the address of the TV has changed: the multicast group should be joined again on the new network
     */
    private void listenSsdp(String ip) throws IOException {
        MulticastSocket socket = new MulticastSocket(null);
        mSsdpSocket = socket;
        socket.setReuseAddress(true);
        socket.bind(new InetSocketAddress(SSDP_PORT));
        socket.setSoTimeout((int) NETWORK_CHECK_MS);
        InetAddress group = InetAddress.getByName(SSDP_ADDRESS);
        NetworkInterface networkInterface = NetworkInterface.getByInetAddress(InetAddress.getByName(ip));
        if (networkInterface != null) {
            socket.joinGroup(new InetSocketAddress(group, SSDP_PORT), networkInterface);
        } else {
            socket.joinGroup(group);
        }
        Log.d(TAG, "SSDP listening");

        byte[] buffer = new byte[2048];
        long checkedMs = SystemClock.elapsedRealtime();
        while (mRunning) {
            if (SystemClock.elapsedRealtime() - checkedMs >= NETWORK_CHECK_MS) {
                checkedMs = SystemClock.elapsedRealtime();
                if (!ip.equals(getLocalIp())) {
                    Log.d(TAG, "Network changed");
                    return;
                }
            }

            DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
            try {
                socket.receive(packet);
            } catch (SocketTimeoutException e) {
                continue; // time to check the network
            }
            String request = new String(packet.getData(), 0, packet.getLength(), "UTF-8");
            if (!request.startsWith("M-SEARCH")) {
                continue;
            }
            String st = getHeader(request, "ST");
            if (!DIAL_ST.equals(st) && !"ssdp:all".equals(st)) {
                continue;
            }
            answerSearch(packet.getAddress(), packet.getPort());
        }
    }

    private void sleepBeforeRetry() {
        if (mRunning) {
            try {
                Thread.sleep(RETRY_MS);
            } catch (InterruptedException e) {
                // stop() was called, see mRunning
            }
        }
    }

    private void answerSearch(InetAddress address, int port) throws UnsupportedEncodingException {
        String ip = getLocalIp();
        if (ip == null) {
            return;
        }
        String response = "HTTP/1.1 200 OK\r\n" +
                "CACHE-CONTROL: max-age=1800\r\n" +
                "EXT:\r\n" +
                "LOCATION: http://" + ip + ":" + HTTP_PORT + "/dd.xml\r\n" +
                "SERVER: Linux/" + Build.VERSION.RELEASE + " UPnP/1.0 SmartFin/1.0\r\n" +
                "ST: " + DIAL_ST + "\r\n" +
                "USN: uuid:" + mUdn + "::" + DIAL_ST + "\r\n" +
                "BOOTID.UPNP.ORG: 1\r\n" +
                "\r\n";
        byte[] data = response.getBytes("UTF-8");
        try (DatagramSocket socket = new DatagramSocket()) {
            socket.send(new DatagramPacket(data, data.length, address, port));
        } catch (IOException e) {
            Log.e(TAG, "SSDP reply failed: %s", e.getMessage());
        }
    }

    // HTTP

    private void runHttp() {
        while (mRunning) {
            try (ServerSocket serverSocket = new ServerSocket()) {
                mHttpSocket = serverSocket;
                serverSocket.setReuseAddress(true);
                serverSocket.bind(new InetSocketAddress(HTTP_PORT));
                Log.d(TAG, "HTTP listening on %s", HTTP_PORT);
                // SmartFin: if stop() ran before the socket existed, mRunning is false and the socket is closed on exit
                while (mRunning) {
                    accept(serverSocket.accept());
                }
            } catch (IOException e) {
                if (mRunning) {
                    Log.e(TAG, "HTTP error: %s", e.getMessage());
                }
            }

            sleepBeforeRetry();
        }
    }

    private void accept(Socket client) {
        try {
            // SmartFin: bounded pool instead of one thread per connection (a LAN flood could exhaust the app)
            mClientPool.execute(() -> handle(client));
        } catch (RejectedExecutionException e) {
            Log.e(TAG, "Too many DIAL connections, dropping one");
            try {
                client.close();
            } catch (IOException ignored) {
            }
        }
    }

    private void handle(Socket client) {
        try (Socket socket = client) {
            socket.setSoTimeout(10_000);
            // SmartFin: whole request must arrive within REQUEST_DEADLINE_MS (slow clients can't hold the pool forever)
            long deadline = System.currentTimeMillis() + REQUEST_DEADLINE_MS;
            InputStream in = socket.getInputStream();
            BufferedReader reader = new BufferedReader(new InputStreamReader(in, "UTF-8"));
            String requestLine = readLineLimited(reader, deadline);
            if (requestLine == null) {
                return;
            }
            String[] parts = requestLine.split(" ");
            if (parts.length < 2) {
                return;
            }
            String method = parts[0];
            String path = parts[1];
            int contentLength = 0;
            String host = null;
            String origin = null;
            String line;
            int headerCount = 0;
            while ((line = readLineLimited(reader, deadline)) != null && !line.isEmpty()) {
                if (++headerCount > MAX_HEADERS) {
                    return; // SmartFin: cap the number of headers
                }
                int colon = line.indexOf(':');
                if (colon <= 0) {
                    continue;
                }
                String name = line.substring(0, colon).trim();
                String value = line.substring(colon + 1).trim();
                if (name.equalsIgnoreCase("Content-Length")) {
                    try {
                        contentLength = Integer.parseInt(value);
                    } catch (NumberFormatException ignored) {
                    }
                } else if (name.equalsIgnoreCase("Host")) {
                    host = value;
                } else if (name.equalsIgnoreCase("Origin")) {
                    origin = value;
                }
            }

            // SmartFin: block browser-based attacks. DNS rebinding sends a foreign Host header, CSRF from a web page
            // sends a web Origin. Native casting apps send neither (DIAL spec: reject disallowed Origins).
            if (!isAllowedHost(host, socket) || ("POST".equals(method) || "DELETE".equals(method)) && !isAllowedOrigin(origin)) {
                Log.e(TAG, "Rejected DIAL request: host=%s origin=%s", host, origin);
                respond(socket.getOutputStream(), "403 Forbidden", null, null, null);
                return;
            }
            String body = "";
            if (contentLength > 0 && contentLength <= MAX_BODY_SIZE) {
                char[] chars = new char[contentLength];
                int read = 0;
                while (read < contentLength) {
                    if (System.currentTimeMillis() > deadline) { // SmartFin: the body counts too
                        throw new IOException("DIAL request too slow");
                    }
                    int count = reader.read(chars, read, contentLength - read);
                    if (count < 0) {
                        break;
                    }
                    read += count;
                }
                body = new String(chars, 0, read);
            }

            OutputStream out = socket.getOutputStream();
            String ip = getLocalIp();
            String base = "http://" + ip + ":" + HTTP_PORT;
            String appPath = "/apps/" + APP_NAME;

            if ("GET".equals(method) && path.startsWith("/dd.xml")) {
                respond(out, "200 OK", "text/xml; charset=utf-8", deviceDescription(),
                        Collections.singletonMap("Application-URL", base + "/apps/"));
            } else if ("GET".equals(method) && stripSlash(path).equals(appPath)) {
                respond(out, "200 OK", "text/xml; charset=utf-8", appStatus(), null);
            } else if ("POST".equals(method) && stripSlash(path).equals(appPath)) {
                String pairingCode = parseForm(body).get("pairingCode");
                String clientHost = socket.getInetAddress() != null ? socket.getInetAddress().getHostAddress() : null;
                if (isThrottled(clientHost)) {
                    // SmartFin: tell the client instead of pretending the launch worked
                    respond(out, "429 Too Many Requests", null, null, null);
                    return;
                }
                mAppRunning = true;
                respond(out, "201 Created", null, null, Collections.singletonMap("Location", base + appPath + "/run"));
                onLaunch(pairingCode, clientHost);
            } else if ("DELETE".equals(method) && path.startsWith(appPath)) {
                mAppRunning = false;
                respond(out, "200 OK", null, null, null);
            } else {
                respond(out, "404 Not Found", null, null, null);
            }
        } catch (IOException e) {
            Log.d(TAG, "HTTP client error: %s", e.getMessage());
        }
    }

    private void onLaunch(String pairingCode, String clientHost) {
        Log.d(TAG, "Launch requested, pairing code present: %s", pairingCode != null);
        if (pairingCode == null) {
            return;
        }

        // SmartFin: trusted devices. A known phone pairs right away (also when SmartFin is in the background). Its address isn't
        // proof enough: RemoteController checks the id of the phone when it joins, see DialTrustStore.
        // A new phone needs approval in a dialog, which is only possible while SmartFin is on screen.
        if (RemoteControlData.instance(mContext).isDialTrustedHost(clientHost)) {
            registerPairing(pairingCode, clientHost);
            return;
        }

        new Handler(Looper.getMainLooper()).post(() -> {
            MotherActivity activity = MotherActivity.getForegroundActivity();
            if (activity == null || activity.isFinishing()) {
                Log.e(TAG, "Pairing from new device %s rejected: SmartFin is not on screen", clientHost);
                MessageHelpers.showLongMessage(mContext, mContext.getString(R.string.dial_open_app_to_allow));
                return;
            }
            showPairingDialog(activity, pairingCode, clientHost);
        });
    }

    /**
     * SmartFin: Allow once / Always allow / Deny for a phone that has not been trusted yet
     */
    private void showPairingDialog(MotherActivity activity, String pairingCode, String clientHost) {
        AppDialogPresenter dialog = AppDialogPresenter.instance(activity);
        String title = activity.getString(R.string.dial_new_device_title, clientHost != null ? clientHost : "?");

        List<OptionItem> options = new ArrayList<>();
        options.add(UiOptionItem.from(activity.getString(R.string.dial_allow_once), option -> {
            dialog.goBack();
            registerPairing(pairingCode, clientHost);
        }));
        options.add(UiOptionItem.from(activity.getString(R.string.dial_always_allow), option -> {
            dialog.goBack();
            RemoteControlData.instance(mContext).addDialTrustedHost(clientHost);
            registerPairing(pairingCode, clientHost);
        }));
        options.add(UiOptionItem.from(activity.getString(R.string.dial_deny), option -> {
            dialog.goBack();
            Log.d(TAG, "Pairing from %s denied by the user", clientHost);
        }));

        dialog.appendStringsCategory(title, options);
        dialog.showDialog(title);
    }

    private void registerPairing(String pairingCode, String clientHost) {
        Thread thread = new Thread(() -> {
            RemoteControlData.instance(mContext).onDialPairing(clientHost);
            if (mRemoteControlService.registerPairingCode(pairingCode)) {
                // SmartFin: make every pairing visible on the TV
                new Handler(Looper.getMainLooper()).post(() ->
                        MessageHelpers.showLongMessage(mContext, mContext.getString(R.string.dial_device_paired)));
                if (mOnLaunch != null) {
                    mOnLaunch.run();
                }
            }
        }, "DialPairing");
        thread.setDaemon(true);
        thread.start();
    }

    /**
     * SmartFin: at most one pairing attempt per device per PAIRING_INTERVAL_MS, so one LAN host can neither spam
     * pairings nor block other phones
     */
    private boolean isThrottled(String clientHost) {
        long now = System.currentTimeMillis();
        String key = clientHost != null ? clientHost : "?";
        synchronized (mLastPairingMs) {
            Long last = mLastPairingMs.get(key);
            if (last != null && now - last < PAIRING_INTERVAL_MS) {
                Log.e(TAG, "Pairing request from %s ignored: too frequent", key);
                return true;
            }
            if (mLastPairingMs.size() > 64) {
                mLastPairingMs.clear(); // keep the map small
            }
            mLastPairingMs.put(key, now);
            return false;
        }
    }

    /**
     * SmartFin: reads one line, at most MAX_LINE_LENGTH chars and only until the request deadline.
     * BufferedReader.readLine() has no limit, so one endless header line could exhaust the heap.
     */
    private static String readLineLimited(BufferedReader reader, long deadline) throws IOException {
        StringBuilder sb = new StringBuilder();
        int c;
        while ((c = reader.read()) != -1) {
            if (System.currentTimeMillis() > deadline || sb.length() > MAX_LINE_LENGTH) {
                throw new IOException("DIAL request too slow or too long");
            }
            if (c == '\n') {
                int len = sb.length();
                if (len > 0 && sb.charAt(len - 1) == '\r') {
                    sb.setLength(len - 1);
                }
                return sb.toString();
            }
            sb.append((char) c);
        }
        return sb.length() > 0 ? sb.toString() : null;
    }

    /**
     * SmartFin: the Host header must name this server - the address the client actually connected to (works with
     * several network interfaces), or localhost
     */
    private static boolean isAllowedHost(String host, Socket socket) {
        if (host == null) {
            return true; // HTTP/1.0 style clients
        }
        String name = host;
        int colon = name.lastIndexOf(':');
        if (colon > 0 && name.indexOf(']') < colon) {
            name = name.substring(0, colon);
        }
        if (name.startsWith("[") && name.endsWith("]")) {
            name = name.substring(1, name.length() - 1);
        }
        InetAddress local = socket.getLocalAddress();
        String localIp = local != null ? local.getHostAddress() : null;
        if (localIp != null && localIp.contains("%")) {
            localIp = localIp.substring(0, localIp.indexOf('%')); // IPv6 scope id
        }
        return name.equals(localIp) || name.equalsIgnoreCase("localhost") || name.equals("127.0.0.1");
    }

    private static boolean isAllowedOrigin(String origin) {
        if (origin == null) {
            return true; // native apps usually send no Origin
        }
        return origin.startsWith("package:") // Android apps (DIAL 2.x)
                || origin.startsWith("ios-app:") // iOS apps (DIAL 2.x)
                || origin.equals("https://youtube.com")
                || (origin.startsWith("https://") && origin.endsWith(".youtube.com") && origin.indexOf('/', 8) == -1);
    }

    private String deviceDescription() {
        return "<?xml version=\"1.0\"?>\n" +
                "<root xmlns=\"urn:schemas-upnp-org:device-1-0\">\n" +
                "  <specVersion><major>1</major><minor>0</minor></specVersion>\n" +
                "  <device>\n" +
                "    <deviceType>urn:dial-multiscreen-org:device:dial:1</deviceType>\n" +
                "    <friendlyName>" + escapeXml(mFriendlyName) + "</friendlyName>\n" +
                "    <manufacturer>SmartFin</manufacturer>\n" +
                "    <modelName>" + escapeXml(Build.MODEL) + "</modelName>\n" +
                "    <UDN>uuid:" + mUdn + "</UDN>\n" +
                "  </device>\n" +
                "</root>";
    }

    private String appStatus() {
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" +
                "<service xmlns=\"urn:dial-multiscreen-org:schemas:dial\" dialVer=\"1.7\">\n" +
                "  <name>" + APP_NAME + "</name>\n" +
                "  <options allowStop=\"false\"/>\n" +
                "  <state>" + (mAppRunning ? "running" : "stopped") + "</state>\n" +
                "</service>";
    }

    private static void respond(OutputStream out, String status, String contentType, String body, Map<String, String> headers) throws IOException {
        byte[] data = body != null ? body.getBytes("UTF-8") : new byte[0];
        StringBuilder head = new StringBuilder("HTTP/1.1 ").append(status).append("\r\n");
        if (headers != null) {
            for (Map.Entry<String, String> header : headers.entrySet()) {
                head.append(header.getKey()).append(": ").append(header.getValue()).append("\r\n");
            }
        }
        if (contentType != null) {
            head.append("Content-Type: ").append(contentType).append("\r\n");
        }
        head.append("Content-Length: ").append(data.length).append("\r\n");
        head.append("Connection: close\r\n\r\n");
        out.write(head.toString().getBytes("UTF-8"));
        out.write(data);
        out.flush();
    }

    // Helpers

    private static String getHeader(String message, String name) {
        for (String line : message.split("\r\n")) {
            int colon = line.indexOf(':');
            if (colon > 0 && line.substring(0, colon).trim().equalsIgnoreCase(name)) {
                return line.substring(colon + 1).trim();
            }
        }
        return null;
    }

    private static Map<String, String> parseForm(String body) {
        Map<String, String> result = new HashMap<>();
        for (String pair : body.split("&")) {
            int eq = pair.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            try {
                result.put(URLDecoder.decode(pair.substring(0, eq), "UTF-8"), URLDecoder.decode(pair.substring(eq + 1), "UTF-8"));
            } catch (Exception ignored) {
            }
        }
        return result;
    }

    private static String stripSlash(String path) {
        int query = path.indexOf('?');
        if (query >= 0) {
            path = path.substring(0, query);
        }
        return path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
    }

    private static String escapeXml(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    private static String getLocalIp() {
        try {
            for (NetworkInterface networkInterface : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!networkInterface.isUp() || networkInterface.isLoopback() || networkInterface.isVirtual()) {
                    continue;
                }
                String name = networkInterface.getName().toLowerCase(Locale.ROOT);
                if (!name.startsWith("wlan") && !name.startsWith("eth")) {
                    continue;
                }
                for (InetAddress address : Collections.list(networkInterface.getInetAddresses())) {
                    if (address instanceof Inet4Address && !address.isLoopbackAddress()) {
                        return address.getHostAddress();
                    }
                }
            }
        } catch (SocketException e) {
            Log.e(TAG, "Can't get local address: %s", e.getMessage());
        }
        return null;
    }

    private static void closeQuietly(DatagramSocket socket) {
        if (socket != null && !socket.isClosed()) {
            socket.close();
        }
    }
}
