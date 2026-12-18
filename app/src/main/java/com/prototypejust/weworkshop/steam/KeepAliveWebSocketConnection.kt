package com.prototypejust.weworkshop.steam

import `in`.dragonbra.javasteam.networking.steam3.Connection
import `in`.dragonbra.javasteam.networking.steam3.NetMsgEventArgs
import `in`.dragonbra.javasteam.networking.steam3.ProtocolTypes
import `in`.dragonbra.javasteam.util.log.LogManager
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.pingInterval
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.http.URLProtocol
import io.ktor.http.path
import io.ktor.websocket.Frame
import io.ktor.websocket.WebSocketSession
import io.ktor.websocket.close
import io.ktor.websocket.readBytes
import io.ktor.websocket.readText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.consumeEach
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.InetAddress
import java.net.InetSocketAddress
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.seconds

/**
 * 带主动心跳的 Steam WebSocket CM 连接。
 *
 * JavaSteam 自带的 WebSocketConnection 默认不会在 30 秒内发任何帧，
 * 等待 Steam Guard 邮件验证码时连接会被服务端空闲断开（匿名连接约 30 秒）。
 * 这里按固定间隔发送 WebSocket Ping，并放宽看门狗阈值，让等待验证码期间
 * 连接保持存活。登录状态下的心跳仍由 SteamKit 的 ClientHeartBeat 负责。
 */
class KeepAliveWebSocketConnection : Connection(), CoroutineScope {

    companion object {
        private val logger = LogManager.getLogger<KeepAliveWebSocketConnection>()

        /** 与 Ktor 的 pingInterval 配合；每 10 秒一个 Ping 足以维持代理/NAT 映射。 */
        private const val PING_INTERVAL_SECONDS = 10L

        /** 空闲看门狗：等待 Guard 验证码最长 10 分钟，给足 11 分钟；
         *  Ping/Pong 或任意帧也会刷新计时，真实断线由会话 isActive 检测。 */
        private const val IDLE_TIMEOUT_MS = 660_000L
    }

    private val job: Job = SupervisorJob()

    private var client: HttpClient? = null

    private var session: WebSocketSession? = null

    private var endpoint: InetSocketAddress? = null

    @Volatile
    private var lastFrameTime = System.currentTimeMillis()

    override val coroutineContext: CoroutineContext = Dispatchers.IO + job

    override fun connect(endPoint: InetSocketAddress, timeout: Int) {
        launch {
            logger.debug("Trying connection to ${endPoint.hostName}:${endPoint.port}")

            try {
                endpoint = endPoint
                lastFrameTime = System.currentTimeMillis()

                client = HttpClient(CIO) {
                    install(WebSockets) {
                        pingInterval = PING_INTERVAL_SECONDS.seconds
                    }
                }

                val ws = client?.webSocketSession {
                    url {
                        host = endPoint.hostName
                        port = endPoint.port
                        protocol = URLProtocol.WSS
                        path("cmsocket/")
                    }
                }

                this@KeepAliveWebSocketConnection.session = ws

                startConnectionMonitoring()

                launch {
                    try {
                        ws?.incoming?.consumeEach { frame ->
                            lastFrameTime = System.currentTimeMillis()
                            when (frame) {
                                is Frame.Binary -> {
                                    onNetMsgReceived(NetMsgEventArgs(frame.readBytes(), currentEndPoint))
                                }

                                is Frame.Close -> disconnect(false)

                                is Frame.Ping -> logger.debug("Received ping")

                                is Frame.Pong -> logger.debug("Received pong")

                                is Frame.Text -> logger.debug("Received plain text ${frame.readText()}")
                            }
                        }
                    } catch (e: CancellationException) {
                        logger.debug("Websocket cancelling: ${e.message}")
                    } catch (e: Exception) {
                        logger.error("An error occurred while receiving data", e)
                        disconnect(false)
                    }
                }

                logger.debug("Connected to ${endPoint.hostName}:${endPoint.port}")
                onConnected()
            } catch (e: Exception) {
                logger.error("An error occurred setting up the web socket client", e)
                disconnect(false)
            }
        }
    }

    override fun disconnect(userInitiated: Boolean) {
        logger.debug("Disconnect called: $userInitiated")
        launch {
            try {
                session?.close()
                client?.close()
            } finally {
                session = null
                client = null
                job.cancelChildren()
            }

            onDisconnected(userInitiated)
        }
    }

    override fun send(data: ByteArray) {
        launch {
            try {
                val frame = Frame.Binary(true, data)
                session?.send(frame)
            } catch (e: Exception) {
                logger.error("An error occurred while sending data", e)
                disconnect(false)
            }
        }
    }

    override fun getLocalIP(): InetAddress = InetAddress.getLocalHost()

    override fun getCurrentEndPoint(): InetSocketAddress? = endpoint

    override fun getProtocolTypes(): ProtocolTypes = ProtocolTypes.WEB_SOCKET

    private fun startConnectionMonitoring() {
        launch {
            while (isActive) {
                if (client?.isActive == false || session?.isActive == false) {
                    logger.error("Client or Session is no longer active")
                    disconnect(userInitiated = false)
                    break
                }

                val timeSinceLastFrame = System.currentTimeMillis() - lastFrameTime
                if (timeSinceLastFrame > IDLE_TIMEOUT_MS) {
                    logger.error("Watchdog: No response for ${IDLE_TIMEOUT_MS / 1000} seconds. Disconnecting from steam")
                    disconnect(userInitiated = false)
                    break
                }

                delay(5_000)
            }
        }
    }
}
