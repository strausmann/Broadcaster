package com.rtm516.mcxboxbroadcast.core;

import com.rtm516.mcxboxbroadcast.core.exceptions.SessionUpdateException;
import com.rtm516.mcxboxbroadcast.core.nethernet.HttpRelaySignaling;
import com.rtm516.mcxboxbroadcast.core.notifications.NotificationManager;
import com.rtm516.mcxboxbroadcast.core.storage.StorageManager;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A failed re-creation of the session (no RTA connection ID in time) must not leave the session
 * looking healthy, otherwise it keeps the dead connection ID and still reports successful updates
 */
class SessionRecreateTest {
    /** An RTA websocket that claims to be open without ever connecting */
    private static class OpenRtaWebsocket extends RtaWebsocketClient {
        OpenRtaWebsocket(SessionManagerCore manager) {
            super(manager);
        }

        @Override
        public boolean isOpen() {
            return true;
        }
    }

    /** A signaling connection that claims to be active without ever connecting */
    private static class ActiveSignaling extends HttpRelaySignaling {
        ActiveSignaling(Logger logger) {
            super(1L, "", InetSocketAddress.createUnresolved("localhost", 19132), null, false, logger);
        }

        @Override
        public boolean isActive() {
            return true;
        }
    }

    /** A manager whose RTA websocket never delivers a connection ID */
    private static class TimeoutManager extends SessionManager {
        int rtaAttempts = 0;

        TimeoutManager(Logger logger) {
            super(proxy(StorageManager.class), proxy(NotificationManager.class), logger);
        }

        @Override
        protected void setupRtaWebsocket() {
            rtaAttempts++;
            super.rtaWebsocket = new OpenRtaWebsocket(this);
        }

        @Override
        protected String waitForConnectionId() throws TimeoutException {
            throw new TimeoutException("test");
        }

        @Override
        public String getXuid() {
            return "1";
        }

        @Override
        public String getTokenHeader() {
            return "";
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> type) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (p, method, args) -> {
            if (method.getReturnType() == Logger.class) {
                return p;
            }
            if (method.getReturnType() == boolean.class) {
                return false;
            }
            return null;
        });
    }

    private static Logger logger() {
        return proxy(Logger.class);
    }

    /** A manager that looks like the first-ever session was healthy before the RTA connection dropped */
    private static TimeoutManager healthyBeforeDrop() throws ReflectiveOperationException {
        Logger logger = logger();
        TimeoutManager manager = new TimeoutManager(logger);
        manager.sessionInfo = new ExpandedSessionInfo("old-connection-id", "1", new SessionInfo("h", "w", 1, 2, "localhost", 19132));

        // The signaling is still the previous, active instance, as it is when only the RTA connection dropped
        Field signaling = SessionManagerCore.class.getDeclaredField("signaling");
        signaling.setAccessible(true);
        signaling.set(manager, new ActiveSignaling(logger));
        return manager;
    }

    @Test
    void failedRecreateIsRetriedOnTheNextCheck() throws ReflectiveOperationException {
        TimeoutManager manager = healthyBeforeDrop();

        assertFalse(manager.checkConnection(), "first re-create times out");
        assertNull(manager.rtaWebsocket, "the half-open websocket must be dropped");
        assertEquals(1, manager.rtaAttempts);

        assertFalse(manager.checkConnection(), "second re-create times out as well");
        assertEquals(2, manager.rtaAttempts, "the next check must try again instead of assuming a healthy session");
    }

    @Test
    void updateIsRefusedWhileTheSessionIsDead() throws ReflectiveOperationException {
        TimeoutManager manager = healthyBeforeDrop();

        // Must throw before any PUT with the stale connection ID is attempted
        SessionUpdateException e = assertThrows(SessionUpdateException.class, manager::updateSession);
        assertTrue(e.getMessage().contains("not established"), "must fail on the dead connection, not on a later step: " + e.getMessage());
        assertEquals("old-connection-id", manager.sessionInfo.getConnectionId());
    }
}
