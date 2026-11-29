package com.traceguard.datasource;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.mysql.cj.conf.IntegerProperty;
import com.mysql.cj.conf.PropertyKey;
import com.mysql.cj.conf.PropertySet;
import java.net.InetAddress;
import java.net.Socket;
import java.net.UnknownHostException;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Properties;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

class DataSourceConnectionServiceTest {
    private MysqlConnectionFactory factory;
    private TargetAddressResolver resolver;
    private DataSourceConnectionService service;
    private ConnectionValidationRequest request;

    @BeforeEach
    void setUp() {
        factory = mock(MysqlConnectionFactory.class);
        resolver = mock(TargetAddressResolver.class);
        service = service("db.test", "192.168.10.0/24,127.0.0.1/32,::1/128,2001:db8::/32", "3306");
        request = new ConnectionValidationRequest("mysql", "db.test", 3306, "northwind_clean", "reader", "secret");
    }

    private DataSourceConnectionService service(String hosts, String cidrs, String ports) {
        return new DataSourceConnectionService(factory, resolver, hosts, cidrs, ports, 5000);
    }

    private static InetAddress ip(String address) throws UnknownHostException { return InetAddress.getByName(address); }

    @Test
    void allowsHostnameOnlyWhenEveryResolvedAddressIsAuthorizedAndClosesConnection() throws Exception {
        InetAddress authorized = ip("192.168.10.15");
        when(resolver.resolve(eq("db.test"), anyLong())).thenReturn(new InetAddress[]{authorized});
        Connection connection = mock(Connection.class);
        Statement statement = mock(Statement.class);
        when(factory.connect(request)).thenAnswer(invocation -> {
            assertSame(authorized, PinnedAddressContext.current("db.test", 3306).address);
            return connection;
        });
        when(connection.createStatement()).thenReturn(statement);

        ConnectionValidationResponse response = service.validate(request);

        assertTrue(response.valid());
        assertFalse(response.toString().contains("secret"));
        verify(connection).setReadOnly(true);
        verify(statement).execute("SELECT 1");
        verify(connection).close();
    }

    @Test
    void rejectsAuthorizedHostnameResolvingOutsideConfiguredNetworks() throws Exception {
        when(resolver.resolve(eq("db.test"), anyLong())).thenReturn(new InetAddress[]{ip("10.0.0.8")});
        assertEquals(403, assertThrows(ResponseStatusException.class, () -> service.validate(request)).getStatusCode().value());
        verifyNoInteractions(factory);
    }

    @Test
    void rejectsMixedAuthorizedAndUnauthorizedDnsAnswers() throws Exception {
        when(resolver.resolve(eq("db.test"), anyLong())).thenReturn(new InetAddress[]{ip("192.168.10.15"), ip("10.0.0.8")});
        assertEquals(403, assertThrows(ResponseStatusException.class, () -> service.validate(request)).getStatusCode().value());
        verifyNoInteractions(factory);
    }

    @Test
    void emptyDestinationAllowlistFailsClosed() {
        service = service("db.test", "", "3306");
        assertEquals(403, assertThrows(ResponseStatusException.class, () -> service.validate(request)).getStatusCode().value());
        verifyNoInteractions(resolver, factory);
    }

    @Test
    void disallowedPortFailsBeforeResolving() {
        var alternate = new ConnectionValidationRequest("mysql", "db.test", 3307, "db", "reader", "secret");
        assertEquals(403, assertThrows(ResponseStatusException.class, () -> service.validate(alternate)).getStatusCode().value());
        verifyNoInteractions(resolver, factory);
    }

    @Test
    void supportsExplicitIpv4Cidr() throws Exception {
        InetAddress authorized = ip("127.0.0.1");
        when(resolver.resolve(eq("db.test"), anyLong())).thenReturn(new InetAddress[]{authorized});
        Connection connection = mock(Connection.class);
        when(factory.connect(request)).thenReturn(connection);
        when(connection.createStatement()).thenReturn(mock(Statement.class));
        assertTrue(service.validate(request).valid());
    }

    @Test
    void supportsExplicitIpv6CidrAndRejectsUnconfiguredIpv6() throws Exception {
        var ipv6Request = new ConnectionValidationRequest("mysql", "db.test", 3306, "db", "reader", "p");
        when(resolver.resolve(eq("db.test"), anyLong())).thenReturn(new InetAddress[]{ip("2001:db8::42")});
        Connection connection = mock(Connection.class);
        when(factory.connect(ipv6Request)).thenReturn(connection);
        when(connection.createStatement()).thenReturn(mock(Statement.class));
        assertTrue(service.validate(ipv6Request).valid());

        service = service("db.test", "192.168.10.0/24", "3306");
        assertEquals(403, assertThrows(ResponseStatusException.class, () -> service.validate(ipv6Request)).getStatusCode().value());
    }

    @Test
    void mapsDnsFailureAndTimeoutToSafeResponses() throws Exception {
        when(resolver.resolve(eq("db.test"), anyLong())).thenThrow(new UnknownHostException("secret-host-internal"));
        ResponseStatusException dnsError = assertThrows(ResponseStatusException.class, () -> service.validate(request));
        assertEquals(400, dnsError.getStatusCode().value());
        assertFalse(dnsError.getReason().contains("secret-host"));

        when(resolver.resolve(eq("db.test"), anyLong())).thenThrow(new TimeoutException("resolver detail"));
        ResponseStatusException timeout = assertThrows(ResponseStatusException.class, () -> service.validate(request));
        assertEquals(504, timeout.getStatusCode().value());
        assertFalse(timeout.getReason().contains("resolver"));
    }

    @Test
    void rejectsUnallowlistedHostBeforeDns() {
        var other = new ConnectionValidationRequest("mysql", "other.test", 3306, "db", "reader", "secret");
        assertEquals(403, assertThrows(ResponseStatusException.class, () -> service.validate(other)).getStatusCode().value());
        verifyNoInteractions(resolver, factory);
    }

    @Test
    void rejectsJdbcUrlInjectionInHostAndDatabase() throws Exception {
        var hostInjection = new ConnectionValidationRequest("mysql", "db.test?x=1", 3306, "db", "reader", "p");
        assertEquals(403, assertThrows(ResponseStatusException.class, () -> service.validate(hostInjection)).getStatusCode().value());
        var dbInjection = new ConnectionValidationRequest("mysql", "db.test", 3306, "db?x=1", "reader", "p");
        assertTrue(jakarta.validation.Validation.buildDefaultValidatorFactory().getValidator().validate(dbInjection).size() > 0);
        verifyNoInteractions(factory);
    }

    @Test
    void mapsDatabaseFailureAndTimeoutWithoutLeakingDetails() throws Exception {
        when(resolver.resolve(eq("db.test"), anyLong())).thenReturn(new InetAddress[]{ip("192.168.10.15")});
        when(factory.connect(request)).thenThrow(new SQLException("password=secret jdbc:mysql://internal", "28000", 1045));
        ResponseStatusException failure = assertThrows(ResponseStatusException.class, () -> service.validate(request));
        assertEquals(400, failure.getStatusCode().value());
        assertFalse(failure.getReason().contains("secret"));
        assertFalse(failure.getReason().contains("jdbc"));

        doThrow(new SQLException("socket timeout secret", "08S01", 0)).when(factory).connect(request);
        ResponseStatusException timeout = assertThrows(ResponseStatusException.class, () -> service.validate(request));
        assertEquals(502, timeout.getStatusCode().value());
        assertFalse(timeout.getReason().contains("secret"));
    }

    @Test
    void configuresIdentityTlsAndKeepsOriginalHostInJdbcUrl() {
        MysqlConnectionFactory realFactory = new MysqlConnectionFactory();
        Properties properties = realFactory.connectionProperties(request);
        assertEquals("VERIFY_IDENTITY", properties.getProperty("sslMode"));
        assertEquals(PinnedMysqlSocketFactory.class.getName(), properties.getProperty("socketFactory"));
        assertFalse(properties.containsKey("hostNameInCertificate"));
        assertEquals("jdbc:mysql://db.test:3306/northwind_clean", realFactory.jdbcUrl(request));
        assertTrue(realFactory.jdbcUrl(new ConnectionValidationRequest("mysql", "2001:db8::1", 3306, "db", "r", "p"))
                .startsWith("jdbc:mysql://[2001:db8::1]:3306/"));
    }

    @Test
    void pinnedSocketFactoryConnectsToTheAuthorizedAddress() throws Exception {
        try (java.net.ServerSocket server = new java.net.ServerSocket(0, 1, ip("127.0.0.1"))) {
            PropertySet properties = mock(PropertySet.class);
            IntegerProperty timeout = mock(IntegerProperty.class);
            when(properties.getIntegerProperty(PropertyKey.connectTimeout)).thenReturn(timeout);
            when(timeout.getValue()).thenReturn(1000);
            PinnedMysqlSocketFactory socketFactory = new PinnedMysqlSocketFactory() {
                @Override protected void configureSocket(Socket socket, PropertySet ignored) { }
            };
            try (PinnedAddressContext context = PinnedAddressContext.install("identity.example", server.getLocalPort(), ip("127.0.0.1"), 2000);
                    Socket socket = socketFactory.connect("identity.example", server.getLocalPort(), properties, 0);
                    Socket accepted = server.accept()) {
                assertEquals("identity.example", PinnedAddressContext.current("identity.example", server.getLocalPort()).host);
                assertEquals(ip("127.0.0.1"), accepted.getInetAddress());
                assertTrue(socket.isConnected());
            }
        }
    }

    @Test
    void overallDeadlineClosesRegisteredSocket() throws Exception {
        Socket socket = new Socket();
        try (PinnedAddressContext context = PinnedAddressContext.install("deadline.test", 3306, ip("127.0.0.1"), 25)) {
            context.register(socket);
            Thread.sleep(100);
            assertTrue(context.timedOut());
            assertTrue(socket.isClosed());
        } finally {
            socket.close();
        }
    }
}
