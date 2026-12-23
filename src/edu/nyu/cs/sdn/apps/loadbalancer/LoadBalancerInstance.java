/*
 * Adapted from the University of Wisconsin CS 640 LoadBalancerInstance
 * distributed in NYU's finalproject-part4-code.zip. See readme.txt.
 */
package edu.nyu.cs.sdn.apps.loadbalancer;

import java.util.ArrayList;
import java.util.List;
import net.floodlightcontroller.packet.IPv4;
import net.floodlightcontroller.util.MACAddress;

/** A virtual Ethernet endpoint and its ordered pool of real servers. */
public final class LoadBalancerInstance {
    private final int virtualIP;
    private final byte[] virtualMAC;
    private final List<Integer> hostIPs;
    private int nextHost;

    public LoadBalancerInstance(int virtualIP, byte[] virtualMAC, List<Integer> hostIPs) {
        if (hostIPs.isEmpty()) {
            throw new IllegalArgumentException("A virtual IP needs at least one backend");
        }
        this.virtualIP = virtualIP;
        this.virtualMAC = virtualMAC.clone();
        this.hostIPs = new ArrayList<Integer>(hostIPs);
    }

    public LoadBalancerInstance(String virtualIP, String virtualMAC, String[] hostIPs) {
        this(IPv4.toIPv4Address(virtualIP), MACAddress.valueOf(virtualMAC).toBytes(),
             parseHosts(hostIPs));
    }

    private static List<Integer> parseHosts(String[] hostIPs) {
        List<Integer> hosts = new ArrayList<Integer>();
        for (String ip : hostIPs) {
            hosts.add(IPv4.toIPv4Address(ip));
        }
        return hosts;
    }

    public int getVirtualIP() {
        return virtualIP;
    }

    public byte[] getVirtualMAC() {
        return virtualMAC.clone();
    }

    int backendCount() {
        return hostIPs.size();
    }

    public synchronized int getNextHostIP() {
        int ip = hostIPs.get(nextHost);
        nextHost = (nextHost + 1) % hostIPs.size();
        return ip;
    }
}
