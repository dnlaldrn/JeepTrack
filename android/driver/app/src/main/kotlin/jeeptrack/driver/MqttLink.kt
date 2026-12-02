package jeeptrack.driver

import org.eclipse.paho.mqttv5.client.IMqttToken
import org.eclipse.paho.mqttv5.client.MqttActionListener
import org.eclipse.paho.mqttv5.client.MqttAsyncClient
import org.eclipse.paho.mqttv5.client.MqttCallback
import org.eclipse.paho.mqttv5.client.MqttConnectionOptions
import org.eclipse.paho.mqttv5.client.MqttDisconnectResponse
import org.eclipse.paho.mqttv5.client.persist.MemoryPersistence
import org.eclipse.paho.mqttv5.common.MqttException
import org.eclipse.paho.mqttv5.common.MqttMessage
import org.eclipse.paho.mqttv5.common.packet.MqttProperties
import java.io.InputStream
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory

/**
 * The phone's MQTT connection (protocol/SPEC.md): client id jeep-<id>, QoS 1, clean start = false, session expiry 3600 s,
 * keepalive 60 s, automatic reconnect. `ssl://` URIs trust only the bundled dev CA; `tcp://` (emulator tests) has no TLS.
 * Publishing while disconnected does nothing: the outbox already holds the report and uploads it as a batch later.
 */
class MqttLink(
    private val settings: DriverSettings,
    private val caPem: () -> InputStream?,
    private val listener: Listener,
) {
    interface Listener {
        fun onConnected()
        fun onDisconnected()
    }

    private var client: MqttAsyncClient? = null
    private val retry = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "mqtt-retry").apply { isDaemon = true } }

    val connected: Boolean get() = client?.isConnected == true

    @Synchronized
    fun start() {
        if (client != null) return
        val id = "jeep-${settings.jeepId}"
        val c = MqttAsyncClient(settings.serverUri, id, MemoryPersistence())
        c.setCallback(object : MqttCallback {
            override fun connectComplete(reconnect: Boolean, serverURI: String?) = listener.onConnected()
            override fun disconnected(disconnectResponse: MqttDisconnectResponse?) = listener.onDisconnected()
            override fun mqttErrorOccurred(exception: MqttException?) {}
            override fun messageArrived(topic: String?, message: MqttMessage?) {}
            override fun deliveryComplete(token: IMqttToken?) {}
            override fun authPacketArrived(reasonCode: Int, properties: MqttProperties?) {}
        })
        val opts = MqttConnectionOptions().apply {
            setUserName(id)
            setPassword(settings.token.toByteArray())
            setCleanStart(false)
            setSessionExpiryInterval(3600L)
            setKeepAliveInterval(60)
            setAutomaticReconnect(true)
            setAutomaticReconnectDelay(1, 30)
            if (settings.serverUri.startsWith("ssl://")) setSocketFactory(trustOnly(caPem()).socketFactory)
        }
        client = c
        connect(c, opts)
    }

    // Paho's automatic reconnect only starts after a first successful connect, so a failed first attempt is retried here.
    private fun connect(c: MqttAsyncClient, opts: MqttConnectionOptions) {
        try {
            c.connect(opts, null, object : MqttActionListener {
                override fun onSuccess(asyncActionToken: IMqttToken?) {}
                override fun onFailure(asyncActionToken: IMqttToken?, exception: Throwable?) = retryLater(c, opts)
            })
        } catch (e: MqttException) {
            retryLater(c, opts)
        }
    }

    private fun retryLater(c: MqttAsyncClient, opts: MqttConnectionOptions) {
        listener.onDisconnected()
        retry.schedule({ synchronized(this) { if (client === c && !c.isConnected) connect(c, opts) } }, 5, TimeUnit.SECONDS)
    }

    /** Disconnects and stops reconnecting. start() builds a fresh client; the broker keeps the session by client id. */
    @Synchronized
    fun stop() {
        val c = client ?: return
        client = null
        try { c.disconnect(2000) } catch (_: MqttException) {}
        try { c.close() } catch (_: MqttException) {}
        listener.onDisconnected()
    }

    fun publishPos(report: ByteArray, onAck: () -> Unit) = publish("pos", report, onAck)

    fun publishBatch(payload: ByteArray, onAck: () -> Unit) = publish("batch", payload, onAck)

    private fun publish(leaf: String, payload: ByteArray, onAck: () -> Unit) {
        val c = client ?: return
        if (!c.isConnected) return
        try {
            c.publish("jeeptrack/v1/jeep/${settings.jeepId}/$leaf", payload, 1, false, null, object : MqttActionListener {
                override fun onSuccess(asyncActionToken: IMqttToken?) = onAck()
                override fun onFailure(asyncActionToken: IMqttToken?, exception: Throwable?) {}
            })
        } catch (_: MqttException) {
            // not connected or too many in flight: the report stays unsent in the outbox
        }
    }

    private fun trustOnly(pem: InputStream?): SSLContext {
        requireNotNull(pem) { "dev CA missing from the app" }
        val ca = pem.use { CertificateFactory.getInstance("X.509").generateCertificate(it) }
        val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null); setCertificateEntry("dev-ca", ca) }
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(ks) }
        return SSLContext.getInstance("TLS").apply { init(null, tmf.trustManagers, null) }
    }
}
