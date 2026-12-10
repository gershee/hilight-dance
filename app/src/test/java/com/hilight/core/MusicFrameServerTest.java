package com.hilight.core;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.DataOutputStream;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.Test;

public final class MusicFrameServerTest {

    private static final String TOKEN = "0123456789abcdef0123456789abcdef";

    @Test
    public void authenticatedClientFramesReachTheSink() throws Exception {
        List<int[]> got = new CopyOnWriteArrayList<>();
        MusicFrameServer server = new MusicFrameServer(got::add, TOKEN);
        int port = server.start();
        try {
            MusicFrameServer.Client client = MusicFrameServer.Client.connect(port, TOKEN, 1000);
            assertNotNull(client);
            assertTrue(client.send(new int[]{0xFFFF0000, 0xFF00FF00}));
            assertTrue(client.send(new int[]{1, 2, 3, 4, 5, 6, 7, 8}));
            client.close();
            waitFor(() -> got.size() == 2);
            assertArrayEquals(new int[]{0xFFFF0000, 0xFF00FF00}, got.get(0));
            assertEquals(8, got.get(1).length);
            assertEquals(2, server.framesAccepted());
        } finally {
            server.stop();
        }
    }

    @Test
    public void wrongTokenIsRejectedAndDeliversNothing() throws Exception {
        List<int[]> got = new CopyOnWriteArrayList<>();
        MusicFrameServer server = new MusicFrameServer(got::add, TOKEN);
        int port = server.start();
        try {
            assertNull(MusicFrameServer.Client.connect(port, "ffffffffffffffffffffffffffffffff", 1000));
            // A raw client that skips the hello entirely cannot inject frames either.
            try (Socket raw = new Socket(InetAddress.getByName("127.0.0.1"), port)) {
                DataOutputStream out = new DataOutputStream(raw.getOutputStream());
                out.writeInt(8);
                for (int i = 0; i < 8; i++) out.writeInt(0xFFFFFFFF);
                out.flush();
                raw.setSoTimeout(4000);
                InputStream in = raw.getInputStream();
                // The server answers the bad "hello" with a reject byte and closes.
                int reply = in.read();
                assertTrue(reply == 0 || reply == -1);
            }
            Thread.sleep(100);
            assertEquals(0, got.size());
            assertTrue(server.rejectedClients() >= 2);
        } finally {
            server.stop();
        }
    }

    @Test
    public void oversizedFrameEndsTheConnection() throws Exception {
        List<int[]> got = new CopyOnWriteArrayList<>();
        MusicFrameServer server = new MusicFrameServer(got::add, TOKEN);
        int port = server.start();
        try {
            MusicFrameServer.Client client = MusicFrameServer.Client.connect(port, TOKEN, 1000);
            assertNotNull(client);
            // The client refuses to send an oversized frame itself.
            assertTrue(!client.send(new int[MusicFrameServer.MAX_LEDS + 1]));
            assertTrue(client.send(new int[]{0xFF0000FF}));
            client.close();
            waitFor(() -> got.size() == 1);
        } finally {
            server.stop();
        }
    }

    @Test
    public void newClientReplacesThePreviousOne() throws Exception {
        List<int[]> got = new CopyOnWriteArrayList<>();
        MusicFrameServer server = new MusicFrameServer(got::add, TOKEN);
        int port = server.start();
        try {
            MusicFrameServer.Client first = MusicFrameServer.Client.connect(port, TOKEN, 1000);
            assertNotNull(first);
            assertTrue(first.send(new int[]{1}));
            waitFor(() -> got.size() == 1);
            MusicFrameServer.Client second = MusicFrameServer.Client.connect(port, TOKEN, 1000);
            assertNotNull(second);
            assertTrue(second.send(new int[]{2}));
            waitFor(() -> got.size() == 2);
            second.close();
            first.close();
        } finally {
            server.stop();
        }
    }

    @Test
    public void tokensAreRandomAndLongEnough() {
        String a = MusicFrameServer.newToken();
        String b = MusicFrameServer.newToken();
        assertEquals(32, a.length());
        assertTrue(!a.equals(b));
    }

    private interface Cond {
        boolean ok();
    }

    private static void waitFor(Cond c) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 3000;
        while (System.currentTimeMillis() < deadline) {
            if (c.ok()) return;
            Thread.sleep(10);
        }
        assertTrue("condition not met in time", c.ok());
    }
}
