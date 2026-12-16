/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.leset0ng.hyperpodsxl.hook;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothServerSocket;
import android.bluetooth.BluetoothSocket;
import android.content.Context;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import io.github.leset0ng.hyperpodsxl.protocol.LoudSoundReduction;

/**
 * Manages the BR/EDR ATT bearer (PSM 0x1F) for AirPods firmware 9A348+.
 *
 * When Apple VendorID spoofing is active, AirPods expect to open the ATT bearer themselves
 * 25-40s after connect and drop the ACL (reason 0x13) if PSM 0x1F is rejected or ATT requests
 * time out. Listening on PSM 0x1F and answering peer ATT requests keeps the link alive and
 * lets Loud Sound Reduction reuse the shared bearer.
 */
final class AttBearerHost {
    private static final String TAG = "HyperPods-XL";
    private static final long RELISTEN_DELAY_MS = 300L;
    private static final long RESPONSE_TIMEOUT_MS = 2000L;

    interface FallbackOpener {
        BluetoothSocket open(BluetoothAdapter adapter, String address) throws IOException;
    }

    private final Context context;
    private final Object lock = new Object();
    private final Object exchangeLock = new Object();
    private final BlockingQueue<byte[]> responseQueue = new LinkedBlockingQueue<>(16);
    private volatile boolean exchangeActive;

    private int session;
    private boolean started;
    private String boundAddress = "";
    private BluetoothServerSocket server;
    private BluetoothSocket bearer;

    AttBearerHost(Context context) {
        this.context = context.getApplicationContext();
    }

    void start(String address) {
        if (address == null || address.isEmpty()) return;
        synchronized (lock) {
            if (started && address.equalsIgnoreCase(boundAddress) && (server != null || bearer != null)) {
                return;
            }
            tearDownLocked();
            session++;
            started = true;
            boundAddress = address;
            startListeningLocked(session);
        }
    }

    void stop() {
        synchronized (lock) {
            if (!started && server == null && bearer == null) return;
            session++;
            started = false;
            boundAddress = "";
            tearDownLocked();
        }
    }

    int exchangeLoudSound(String deviceAddress, Integer target, FallbackOpener opener) throws IOException {
        synchronized (exchangeLock) {
            BluetoothSocket activeBearer;
            int activeSession;
            synchronized (lock) {
                activeBearer = bearer;
                activeSession = session;
                if (activeBearer != null && !activeBearer.isConnected()) {
                    bearer = null;
                    closeQuietly(activeBearer);
                    activeBearer = null;
                }
            }
            if (activeBearer != null) {
                return exchangeOnSharedBearer(activeBearer, target);
            }
            return exchangeOnFallbackSocket(deviceAddress, target, opener, activeSession);
        }
    }

    private int exchangeOnSharedBearer(BluetoothSocket socket, Integer target) throws IOException {
        responseQueue.clear();
        exchangeActive = true;
        try {
        InputStream queueIn = new InputStream() {
            @Override public int read() throws IOException {
                byte[] one = new byte[1];
                int n = read(one, 0, 1);
                return n < 0 ? -1 : one[0] & 0xff;
            }

            @Override public int read(byte[] b, int off, int len) throws IOException {
                if (!socket.isConnected()) return -1;
                try {
                    byte[] pdu = responseQueue.poll(RESPONSE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
                    if (pdu == null) throw new IOException("ATT response timeout");
                    int count = Math.min(len, pdu.length);
                    System.arraycopy(pdu, 0, b, off, count);
                    return count;
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted waiting for ATT response", e);
                }
            }
        };
        OutputStream syncOut = new OutputStream() {
            @Override public void write(int b) throws IOException { write(new byte[]{(byte) b}, 0, 1); }

            @Override public void write(byte[] b, int off, int len) throws IOException {
                OutputStream out = socket.getOutputStream();
                synchronized (socket) {
                    out.write(b, off, len);
                    out.flush();
                }
            }
        };
        return LoudSoundReduction.exchange(queueIn, syncOut, target);
        } finally {
            exchangeActive = false;
            responseQueue.clear();
        }
    }

    private int exchangeOnFallbackSocket(String deviceAddress, Integer target,
            FallbackOpener opener, int expectedSession) throws IOException {
        BluetoothManager manager = context.getSystemService(BluetoothManager.class);
        BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
        if (adapter == null || !adapter.isEnabled()) throw new IOException("Bluetooth adapter unavailable");

        // Closing an outbound L2CAP socket on PSM 0x1F unregisters the server listener on some stacks.
        synchronized (lock) {
            stopListeningLocked();
        }
        BluetoothSocket own = null;
        try {
            own = opener.open(adapter, deviceAddress);
            own.connect();
            return LoudSoundReduction.exchange(own.getInputStream(), own.getOutputStream(), target);
        } finally {
            closeQuietly(own);
            try {
                Thread.sleep(RELISTEN_DELAY_MS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            synchronized (lock) {
                if (started && session == expectedSession && server == null && bearer == null) {
                    startListeningLocked(expectedSession);
                }
            }
        }
    }

    private void startListeningLocked(int currentSession) {
        if (!started || session != currentSession || server != null) return;
        BluetoothManager manager = context.getSystemService(BluetoothManager.class);
        BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
        if (adapter == null || !adapter.isEnabled()) return;

        BluetoothServerSocket listener;
        try {
            Method listen = adapter.getClass().getDeclaredMethod("listenUsingInsecureL2capOn", int.class);
            listen.setAccessible(true);
            listener = (BluetoothServerSocket) listen.invoke(adapter, LoudSoundReduction.PSM);
        } catch (Throwable error) {
            DiagnosticLog.w(TAG, "ATT PSM 0x1F listener unavailable", error);
            return;
        }
        if (listener == null) return;
        server = listener;
        DiagnosticLog.i(TAG, "Listening on BR/EDR ATT PSM 0x1F");
        Thread acceptThread = new Thread(() -> acceptLoop(currentSession, listener), "hyperpods-att-accept");
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    private void acceptLoop(int currentSession, BluetoothServerSocket listener) {
        while (true) {
            BluetoothSocket peer;
            try {
                peer = listener.accept();
            } catch (IOException | RuntimeException ignored) {
                return;
            }
            if (peer == null) continue;
            BluetoothDevice remote = peer.getRemoteDevice();
            boolean adopted;
            synchronized (lock) {
                boolean addressOk = remote != null && boundAddress.equalsIgnoreCase(remote.getAddress());
                if (!started || session != currentSession || server != listener || !addressOk) {
                    adopted = false;
                } else {
                    if (bearer != null && bearer != peer) closeQuietly(bearer);
                    bearer = peer;
                    responseQueue.clear();
                    adopted = true;
                }
            }
            if (!adopted) {
                closeQuietly(peer);
                synchronized (lock) {
                    if (!started || session != currentSession || server != listener) return;
                }
                continue;
            }
            DiagnosticLog.i(TAG, "Adopted AirPods ATT bearer on PSM 0x1F");
            runReaderLoop(peer);
            synchronized (lock) {
                if (bearer == peer) bearer = null;
            }
            closeQuietly(peer);
            DiagnosticLog.i(TAG, "AirPods ATT bearer closed");
        }
    }

    private void runReaderLoop(BluetoothSocket socket) {
        byte[] buffer = new byte[1024];
        try {
            InputStream in = socket.getInputStream();
            while (true) {
                int len = in.read(buffer);
                if (len < 0) break;
                if (len == 0) continue;
                byte[] pdu = Arrays.copyOfRange(buffer, 0, len);
                byte[] reply = LoudSoundReduction.respondToPeer(pdu);
                if (reply != null) {
                    OutputStream out = socket.getOutputStream();
                    synchronized (socket) {
                        out.write(reply);
                        out.flush();
                    }
                } else if (exchangeActive && (pdu[0] & 0xff) != 0x1b) {
                    responseQueue.offer(pdu);
                }
            }
        } catch (IOException | RuntimeException ignored) {}
    }

    private void stopListeningLocked() {
        BluetoothServerSocket s = server;
        server = null;
        if (s != null) {
            try { s.close(); } catch (IOException ignored) {}
        }
    }

    private void tearDownLocked() {
        stopListeningLocked();
        BluetoothSocket b = bearer;
        bearer = null;
        closeQuietly(b);
        responseQueue.clear();
    }

    private static void closeQuietly(BluetoothSocket socket) {
        if (socket == null) return;
        try { socket.close(); } catch (IOException ignored) {}
    }
}
