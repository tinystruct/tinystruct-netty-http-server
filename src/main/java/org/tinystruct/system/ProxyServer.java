package org.tinystruct.system;

import io.netty.channel.EventLoopGroup;
import io.netty.channel.IoHandlerFactory;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.epoll.Epoll;
import io.netty.channel.epoll.EpollIoHandler;
import io.netty.channel.nio.NioIoHandler;
import org.tinystruct.AbstractApplication;

public abstract class ProxyServer extends AbstractApplication {
    protected final EventLoopGroup bossgroup;
    protected final EventLoopGroup workgroup;

    public ProxyServer() {
        // Netty 4.2: one event loop group type, with the transport chosen by its IoHandler.
        IoHandlerFactory ioHandlerFactory = Epoll.isAvailable() ? EpollIoHandler.newFactory() : NioIoHandler.newFactory();
        this.bossgroup = new MultiThreadIoEventLoopGroup(1, ioHandlerFactory);
        this.workgroup = new MultiThreadIoEventLoopGroup(ioHandlerFactory);
    }
}
