package com.vapk.tv.xray

import io.grpc.CallOptions
import io.grpc.ManagedChannel
import io.grpc.MethodDescriptor
import io.grpc.okhttp.OkHttpChannelBuilder
import io.grpc.stub.ClientCalls
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream

/**
 * Minimal raw-protobuf gRPC client for Xray's RoutingService.OverrideBalancerTarget.
 *
 * Keeping the protobuf encoding local avoids pulling generated Xray proto classes into the APK.
 */
object XrayApiClient {
    private val RAW_MARSHALLER = object : MethodDescriptor.Marshaller<ByteArray> {
        override fun stream(value: ByteArray): InputStream = ByteArrayInputStream(value)
        override fun parse(stream: InputStream): ByteArray = stream.readBytes()
    }

    private val OVERRIDE_BALANCER_TARGET: MethodDescriptor<ByteArray, ByteArray> =
        MethodDescriptor.newBuilder<ByteArray, ByteArray>()
            .setType(MethodDescriptor.MethodType.UNARY)
            .setFullMethodName("xray.app.router.command.RoutingService/OverrideBalancerTarget")
            .setRequestMarshaller(RAW_MARSHALLER)
            .setResponseMarshaller(RAW_MARSHALLER)
            .build()

    fun overrideBalancerTarget(port: Int, balancerTag: String, targetTag: String, timeoutMs: Long = 2000): Boolean {
        val channel: ManagedChannel = OkHttpChannelBuilder.forAddress("127.0.0.1", port)
            .usePlaintext()
            .build()
        return try {
            val request = encodeOverrideRequest(balancerTag, targetTag)
            ClientCalls.blockingUnaryCall(
                channel,
                OVERRIDE_BALANCER_TARGET,
                CallOptions.DEFAULT.withDeadlineAfter(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS),
                request,
            )
            true
        } catch (_: Throwable) {
            false
        } finally {
            channel.shutdownNow()
        }
    }

    internal fun encodeOverrideRequest(balancerTag: String, targetTag: String): ByteArray {
        val out = ByteArrayOutputStream()
        writeStringField(out, 1, balancerTag)
        writeStringField(out, 2, targetTag)
        return out.toByteArray()
    }

    private fun writeStringField(out: ByteArrayOutputStream, field: Int, value: String) {
        out.write((field shl 3) or 2)
        val bytes = value.toByteArray(Charsets.UTF_8)
        writeVarint(out, bytes.size.toLong())
        out.write(bytes)
    }

    private fun writeVarint(out: ByteArrayOutputStream, value: Long) {
        var v = value
        while (true) {
            if (v and 0x7FL.inv() == 0L) {
                out.write(v.toInt())
                return
            }
            out.write(((v and 0x7F) or 0x80).toInt())
            v = v ushr 7
        }
    }
}
