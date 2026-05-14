package net.rsprox.proxy.server

import com.github.michaelbull.logging.InlineLogger
import io.netty.channel.Channel
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.SimpleChannelInboundHandler
import net.rsprox.proxy.channel.getPort
import net.rsprox.proxy.channel.replace
import net.rsprox.proxy.connection.ProxyConnectionContainer
import net.rsprox.proxy.server.prot.LoginServerProt

public class ServerJs5LoginHandler(
    private val clientChannel: Channel,
    private val connections: ProxyConnectionContainer,
) : SimpleChannelInboundHandler<ServerPacket<LoginServerProt>>() {
    override fun channelRead0(
        ctx: ChannelHandlerContext,
        msg: ServerPacket<LoginServerProt>,
    ) {
        val response = msg.prot
        if (response != LoginServerProt.SUCCESSFUL) {
            logger.debug { "Unexpected Js5 server response: $response, closing channel" }
            connections.getSessionMonitorOrNull(clientChannel.getPort())
                ?.onConnectionEvent("[SERVER] \u2190 JS5 login: REJECTED (${response.name}) \u2014 closing channel")
            clientChannel.writeAndFlush(msg.encode(ctx.alloc()))
            ctx.close()
            return
        }
        logger.debug { "Js5 login successful, switching to response decoding" }
        connections.getSessionMonitorOrNull(clientChannel.getPort())
            ?.onConnectionEvent("[SERVER] \u2190 JS5 login: ACCEPTED \u2014 cache sync now active")
        clientChannel.writeAndFlush(msg.encode(ctx.alloc()))
        val pipeline = ctx.channel().pipeline()
        pipeline.replace<ServerGenericDecoder<*>>(ServerJs5ResponseDecoder(clientChannel))
        pipeline.replace<ServerJs5LoginHandler>(ServerRelayHandler(clientChannel))
    }

    private companion object {
        private val logger = InlineLogger()
    }
}
