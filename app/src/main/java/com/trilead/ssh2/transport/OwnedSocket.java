package com.trilead.ssh2.transport;

import com.trilead.ssh2.IpVersion;
import java.io.IOException;
import java.net.Socket;

/**
 * Сокет тем же способом, каким его открывает сама sshlib (IPv4 и IPv6 наперегонки), но отдаёт его нам: закрыть зависшее
 * соединение можно только через сокет (HostConnection.close). В пакете sshlib, потому что HappyEyeballsConnector закрыт в нём.
 */
public final class OwnedSocket {
    private OwnedSocket() {}

    public static Socket open(String host, int port, int timeoutMs) throws IOException {
        return new HappyEyeballsConnector().connect(host, port, timeoutMs, IpVersion.IPV4_AND_IPV6);
    }
}
