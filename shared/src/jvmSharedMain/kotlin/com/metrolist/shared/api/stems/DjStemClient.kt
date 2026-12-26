/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.api.stems

import com.metrolist.shared.cast.isLocalNetworkAddress
import com.metrolist.shared.network.bodyAsBytesLimited
import com.metrolist.shared.network.bodyAsTextLimited
import com.metrolist.shared.network.sharedHttpEngine
import com.metrolist.shared.playback.DjDiagnostics
import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.timeout
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.forms.MultiPartFormDataContent
import io.ktor.client.request.forms.formData
import io.ktor.client.request.header
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.setBody
import io.ktor.client.request.url
import io.ktor.client.statement.HttpResponse
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.IOException
import java.net.InetAddress
import java.net.URI

enum class DjStemKind(
    internal val path: String,
) {
    VOCALS("vocals"),
    INSTRUMENTAL("instrumental"),
}

enum class DjStemJobState {
    WAITING,
    DONE,
    FAILED,

    /** The server does not have the job, or no longer. */
    UNKNOWN,
}

/**
 * Talks to a server that separates the voice of a song from its music. The user gives its [address] and [key]; docs/dj-stems.md
 * describes what it must answer. Requests are never repeated here; that is up to the caller.
 *
 * A server at home usually has no certificate, so plain HTTP is accepted, but only to an address inside the local network
 * or a Tailscale one. It goes through an engine of its own, so the ban on plain HTTP stays in force for the rest of the app.
 */
class DjStemClient(
    private val address: () -> String,
    private val key: () -> String,
) : DjStemServer {
    private val plainClient by lazy { HttpClient(CIO) { configure() } }
    private val secureClient by lazy { HttpClient(sharedHttpEngine) { configure() } }

    private fun HttpClientConfig<*>.configure() {
        install(HttpTimeout)
        // A redirect could carry the key and the audio to somewhere the user did not choose.
        followRedirects = false
        expectSuccess = false
    }

    override suspend fun check(): DjStemServerStatus =
        try {
            when (val target = target()) {
                is Target.Refused -> {
                    target.status
                }

                is Target.Base -> {
                    val health =
                        call(target, HttpMethod.Get, "/health", CHECK_TIMEOUT_MS) { response ->
                            val body = response.takeIf { it.status.isSuccess() }?.json()
                            when {
                                response.rejectsKey() -> {
                                    DjStemServerStatus.KeyRejected
                                }

                                body?.text("status") == null -> {
                                    DjStemServerStatus.NotAStemServer
                                }

                                else -> {
                                    DjStemServerStatus.Ready(body.text("model").orEmpty(), body.text("device").orEmpty())
                                }
                            }
                        }
                    // A server may answer /health to anyone, so the key is tried on a job that does not exist.
                    val keyRejected =
                        health is DjStemServerStatus.Ready &&
                            call(target, HttpMethod.Get, "/v1/jobs/$NO_JOB", CHECK_TIMEOUT_MS) { it.rejectsKey() }
                    if (keyRejected) DjStemServerStatus.KeyRejected else health
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            DjDiagnostics.log { "stem server check failed: ${describe(error)}" }
            DjStemServerStatus.Unreachable
        }

    /** Hands [wav] over and returns the id of the job. The server is told nothing about the song. */
    suspend fun separate(wav: ByteArray): String =
        call(base(), HttpMethod.Post, "/v1/separate", TRANSFER_TIMEOUT_MS, body = wav) { response ->
            response.requireSuccess()
            response.json()?.text("id")?.takeIf { JOB_ID.matches(it) } ?: throw IOException("no job id in the answer")
        }

    suspend fun state(id: String): DjStemJobState =
        call(base(), HttpMethod.Get, "/v1/jobs/$id", CHECK_TIMEOUT_MS) { response ->
            if (response.status == HttpStatusCode.NotFound) return@call DjStemJobState.UNKNOWN
            response.requireSuccess()
            when (val status = response.json()?.text("status")) {
                "queued", "running" -> DjStemJobState.WAITING
                "done" -> DjStemJobState.DONE
                "error" -> DjStemJobState.FAILED
                else -> throw IOException("unknown job status ${status?.take(20)}")
            }
        }

    /** The FLAC of one [kind] of a finished job. */
    suspend fun download(
        id: String,
        kind: DjStemKind,
    ): ByteArray =
        call(base(), HttpMethod.Get, "/v1/jobs/$id/${kind.path}", TRANSFER_TIMEOUT_MS) { response ->
            response.requireSuccess()
            response.bodyAsBytesLimited(MAX_STEM_BYTES) ?: throw IOException("${kind.path} is over $MAX_STEM_BYTES bytes")
        }

    suspend fun delete(id: String) {
        call(base(), HttpMethod.Delete, "/v1/jobs/$id", CHECK_TIMEOUT_MS) {}
    }

    fun describe(error: Throwable): String = DjDiagnostics.describeError(error, key())

    private sealed interface Target {
        class Base(
            val url: String,
            val secure: Boolean,
        ) : Target

        class Refused(
            val status: DjStemServerStatus,
        ) : Target
    }

    private suspend fun base(): Target.Base =
        when (val target = target()) {
            is Target.Base -> target
            is Target.Refused -> throw IOException("address refused: ${target.status}")
        }

    private suspend fun target(): Target {
        val typed = address().trim().trimEnd('/')
        val uri = runCatching { URI(if ("://" in typed) typed else "http://$typed") }.getOrNull()
        val host = uri?.host?.removeSurrounding("[", "]")
        if (host.isNullOrBlank() || uri.userInfo != null || uri.query != null || uri.fragment != null) {
            return Target.Refused(DjStemServerStatus.InvalidAddress)
        }
        return when (uri.scheme.lowercase()) {
            "https" -> {
                Target.Base(uri.toString(), secure = true)
            }

            "http" -> {
                val addresses = withContext(Dispatchers.IO) { InetAddress.getAllByName(host) }
                if (addresses.all { isLocalNetworkAddress(it) || it.isTailscale() }) {
                    Target.Base(uri.toString(), secure = false)
                } else {
                    Target.Refused(DjStemServerStatus.NeedsHttps)
                }
            }

            else -> {
                Target.Refused(DjStemServerStatus.InvalidAddress)
            }
        }
    }

    // 100.64.0.0/10. Tailscale encrypts what travels between its devices.
    private fun InetAddress.isTailscale(): Boolean = address.size == 4 && address[0].toInt() == 100 && (address[1].toInt() and 0xc0) == 0x40

    private suspend fun <T> call(
        target: Target.Base,
        method: HttpMethod,
        path: String,
        timeoutMs: Long,
        body: ByteArray? = null,
        read: suspend (HttpResponse) -> T,
    ): T {
        val request: HttpRequestBuilder.() -> Unit = {
            this.method = method
            url(target.url + path)
            key().takeIf(String::isNotBlank)?.let { header(HttpHeaders.Authorization, "Bearer ${it.trim()}") }
            timeout {
                requestTimeoutMillis = timeoutMs
                socketTimeoutMillis = timeoutMs
                connectTimeoutMillis = CHECK_TIMEOUT_MS
            }
            if (body != null) {
                setBody(
                    MultiPartFormDataContent(
                        formData {
                            append(
                                "file",
                                body,
                                Headers.build {
                                    append(HttpHeaders.ContentType, "audio/wav")
                                    append(HttpHeaders.ContentDisposition, "filename=\"clip.wav\"")
                                },
                            )
                        },
                    ),
                )
            }
        }
        val client = if (target.secure) secureClient else plainClient
        return client.prepareRequest(request).execute { read(it) }
    }

    private fun HttpResponse.rejectsKey() = status == HttpStatusCode.Unauthorized || status == HttpStatusCode.Forbidden

    private fun HttpResponse.requireSuccess() {
        if (!status.isSuccess()) throw IOException("HTTP ${status.value}")
    }

    private suspend fun HttpResponse.json(): JsonObject? =
        bodyAsTextLimited(MAX_JSON_BYTES)?.let { runCatching { Json.parseToJsonElement(it).jsonObject }.getOrNull() }

    private fun JsonObject.text(name: String): String? = runCatching { this[name]?.jsonPrimitive?.contentOrNull }.getOrNull()

    private companion object {
        const val CHECK_TIMEOUT_MS = 10_000L
        const val TRANSFER_TIMEOUT_MS = 120_000L
        const val NO_JOB = "none"
        const val MAX_JSON_BYTES = 64 * 1024
        const val MAX_STEM_BYTES = 32 * 1024 * 1024
        val JOB_ID = Regex("[A-Za-z0-9_-]{1,128}")
    }
}
