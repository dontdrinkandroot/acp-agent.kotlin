package net.dontdrinkandroot.acpagent.e2e

import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.Executors

/**
 * An in-process HTTP server bound to an ephemeral loopback port: the
 * boilerplate the e2e mocks share (create, executor, port lookup, stop), so a
 * mock only declares its contexts. Loopback-only by construction - a mock must
 * never be reachable from the network the suite runs in.
 */
internal class LocalHttpServer {

    private var server: HttpServer? = null

    /** The bound port; valid between [start] and [stop]. */
    val port: Int
        get() = server!!.address.port

    /** Serves the contexts [configure] declares (it runs before the first request). */
    fun start(configure: HttpServer.() -> Unit) {
        val http = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        http.executor = Executors.newCachedThreadPool()
        http.configure()
        http.start()
        server = http
    }

    fun stop() {
        server?.stop(0)
    }
}
