package com.traceguard.datasource;

import com.mysql.cj.conf.PropertyKey;
import com.mysql.cj.conf.PropertySet;
import com.mysql.cj.protocol.StandardSocketFactory;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketException;

/** Uses the URL hostname for TLS identity while opening TCP only to the authorized pinned IP. */
public class PinnedMysqlSocketFactory extends StandardSocketFactory {
    @SuppressWarnings("unchecked")
    @Override
    public <T extends java.io.Closeable> T connect(String hostname, int portNumber, PropertySet properties, int loginTimeout) throws IOException {
        PinnedAddressContext context = PinnedAddressContext.current(hostname, portNumber);
        this.host = hostname;
        this.port = portNumber;
        this.loginTimeoutCountdown = loginTimeout;
        this.rawSocket = createSocket(properties);
        try {
            configureSocket(this.rawSocket, properties);
            context.register(this.rawSocket);
            int timeout = properties.getIntegerProperty(PropertyKey.connectTimeout).getValue();
            this.rawSocket.connect(new InetSocketAddress(context.address, portNumber), timeout);
            this.sslSocket = this.rawSocket;
            return (T) this.rawSocket;
        } catch (IOException | RuntimeException error) {
            try { this.rawSocket.close(); } catch (IOException ignored) { }
            this.rawSocket = null;
            throw error;
        }
    }
}
