package com.traceguard.datasource;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.concurrent.TimeoutException;

public interface TargetAddressResolver {
    InetAddress[] resolve(String host, long remainingTimeoutMs) throws UnknownHostException, TimeoutException;
}
