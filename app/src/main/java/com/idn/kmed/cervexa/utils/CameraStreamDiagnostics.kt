package com.idn.kmed.cervexa.utils

import android.bluetooth.BluetoothManager
import android.content.Context
import android.net.Network
import android.net.wifi.WifiManager
import android.os.Build
import com.alexvas.rtsp.parser.RtpHeaderParser
import com.alexvas.rtsp.parser.UdpRtpReorderBuffer
import com.alexvas.utils.VideoCodecUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.util.Locale

/**
 * Alat diagnostik satu-klik untuk kamera Wi-Fi Elikliv MS2 (192.168.1.1):
 * 1. Membaca kondisi radio Wi-Fi (RSSI, LinkSpeed, Frekuensi) & status Bluetooth tablet.
 * 2. Memindai port terbuka kamera (554, 80, 8080, 3333 Jieli CTP, 2224, 8554).
 * 3. Menguji endpoint RTSP alternatif (XXX.sd, 264_rt, jpeg_rt, mjpeg_rt, dll.) via DESCRIBE + meringkas SDP.
 * 4. Menangkap paket RTP UDP selama 5 detik pada stream utama untuk mengukur packet loss, out-of-order,
 *    bitrate, FPS, ukuran/interval IDR Keyframe, dan contoh loncatan sequence number.
 */
object CameraStreamDiagnostics {

    private const val CAMERA_HOST = "192.168.1.1"
    private const val RTSP_PORT = 554
    private const val DEFAULT_PATH = "/264_pcm_rt/XXX.hd"

    private val CANDIDATE_PORTS = intArrayOf(554, 80, 8080, 3333, 2224, 8554)

    val CANDIDATE_RTSP_PATHS = listOf(
        "/264_pcm_rt/XXX.hd",
        "/264_pcm_rt/XXX.sd",
        "/264_rt/XXX.hd",
        "/264_rt/XXX.sd",
        "/jpeg_rt/XXX.hd",
        "/jpeg_rt/XXX.sd",
        "/mjpeg_rt/XXX.hd",
        "/live/ch0"
    )

    data class RtspResponse(
        val statusCode: Int,
        val statusLine: String,
        val headers: Map<String, String>,
        val body: String
    )

    data class SdpSummary(
        val videoPayloadType: Int,
        val videoCodec: String,
        val videoControl: String?,
        val audioCodec: String?,
        val sdpLines: List<String>
    )

    data class EndpointProbeResult(
        val path: String,
        val statusCode: Int,
        val summary: String,
        val sdp: SdpSummary? = null
    )

    data class RtpProbeStats(
        val durationMs: Long,
        val totalPackets: Int,
        val totalBytes: Long,
        val totalFrames: Int,
        val nonVideoPackets: Int,
        val rawDroppedPackets: Long,
        val outOfOrderPackets: Int,
        val afterReorderDroppedPackets: Long,
        val maxBurstGap: Int,
        val idrCount: Int,
        val avgIdrIntervalMs: Long,
        val avgIdrPackets: Int,
        val maxIdrPackets: Int,
        val sampleGaps: List<String>
    ) {
        val bitrateMbps: Double
            get() = if (durationMs > 0) (totalBytes * 8.0) / (durationMs * 1000.0) else 0.0

        val fps: Double
            get() = if (durationMs > 0) (totalFrames * 1000.0) / durationMs else 0.0

        val lossPercentAfterReorder: Double
            get() {
                val expected = totalPackets + afterReorderDroppedPackets
                return if (expected > 0) (afterReorderDroppedPackets * 100.0) / expected else 0.0
            }
    }

    /**
     * Pure analyzer untuk paket RTP video UDP (dapat diuji langsung lewat JVM unit test).
     */
    class RtpProbeAnalyzer(
        private val videoPayloadType: Int = 96,
        maxReorderPackets: Int = 64,
        maxReorderWaitMs: Long = 40L
    ) {
        private val reorder = UdpRtpReorderBuffer(maxReorderPackets, maxReorderWaitMs)

        private var firstArrivalMs: Long = -1L
        private var lastArrivalMs: Long = -1L

        private var hasRawSeq = false
        private var lastRawSeq = 0
        private var rawDropped: Long = 0L
        private var outOfOrder: Int = 0
        private var maxBurstGap: Int = 0

        private var totalPackets: Int = 0
        private var totalBytes: Long = 0L
        private var totalFrames: Int = 0
        private var nonVideoPackets: Int = 0

        private var inIdrFrame = false
        private var currentIdrPackets = 0
        private var idrCount = 0
        private var totalIdrPackets = 0
        private var maxIdrPackets = 0
        private val idrTimestampsMs = mutableListOf<Long>()

        private val sampleGaps = mutableListOf<String>()

        private val reorderCallback = object : UdpRtpReorderBuffer.DeliveryCallback {
            override fun onSequenceGap(droppedCount: Int) {
                if (droppedCount > maxBurstGap) maxBurstGap = droppedCount
            }

            override fun onPacketReady(packet: UdpRtpReorderBuffer.BufferedRtpPacket) {
                inspectVideoPayload(packet)
            }
        }

        fun onRawUdpPacket(packetBytes: ByteArray, length: Int, arrivalMs: Long) {
            val header = RtpHeaderParser.parseUdpPacket(packetBytes, length) ?: return
            if (header.payloadType != videoPayloadType) {
                nonVideoPackets++
                return
            }

            if (firstArrivalMs < 0L) firstArrivalMs = arrivalMs
            lastArrivalMs = arrivalMs
            totalPackets++
            totalBytes += header.payloadSize.toLong()
            if (header.marker == 1) totalFrames++

            val seq = header.sequenceNumber and 0xFFFF
            if (!hasRawSeq) {
                hasRawSeq = true
                lastRawSeq = seq
            } else {
                val expected = (lastRawSeq + 1) and 0xFFFF
                val diff = UdpRtpReorderBuffer.seqDiff(seq, expected)
                if (diff > 0) {
                    rawDropped += diff.toLong()
                    if (sampleGaps.size < 6) {
                        val nalHint = describeNalByte(packetBytes, header.payloadOffset, header.payloadSize)
                        val relMs = arrivalMs - firstArrivalMs
                        sampleGaps.add("t=${relMs}ms seq:$lastRawSeq->$seq (hilang $diff, $nalHint)")
                    }
                    lastRawSeq = seq
                } else if (diff < 0) {
                    outOfOrder++
                } else {
                    lastRawSeq = seq
                }
            }

            val payloadCopy = packetBytes.copyOfRange(header.payloadOffset, header.payloadOffset + header.payloadSize)
            val buffered = UdpRtpReorderBuffer.BufferedRtpPacket(header, payloadCopy, payloadCopy.size, arrivalMs)
            reorder.push(buffered, reorderCallback)
        }

        fun finish(nowMs: Long): RtpProbeStats {
            reorder.flushExpiredIfNeeded(nowMs + 100L, reorderCallback)
            if (inIdrFrame && currentIdrPackets > 0) {
                finalizeIdr()
            }
            val durMs = if (firstArrivalMs >= 0L && lastArrivalMs > firstArrivalMs) {
                lastArrivalMs - firstArrivalMs
            } else {
                0L
            }
            val avgIdrInterval = if (idrTimestampsMs.size >= 2) {
                var sum = 0L
                for (i in 1 until idrTimestampsMs.size) {
                    sum += (idrTimestampsMs[i] - idrTimestampsMs[i - 1])
                }
                sum / (idrTimestampsMs.size - 1)
            } else {
                0L
            }
            val avgIdrPkts = if (idrCount > 0) totalIdrPackets / idrCount else 0
            return RtpProbeStats(
                durationMs = durMs,
                totalPackets = totalPackets,
                totalBytes = totalBytes,
                totalFrames = totalFrames,
                nonVideoPackets = nonVideoPackets,
                rawDroppedPackets = rawDropped,
                outOfOrderPackets = outOfOrder,
                afterReorderDroppedPackets = reorder.totalDroppedPackets,
                maxBurstGap = maxBurstGap,
                idrCount = idrCount,
                avgIdrIntervalMs = avgIdrInterval,
                avgIdrPackets = avgIdrPkts,
                maxIdrPackets = maxIdrPackets,
                sampleGaps = sampleGaps.toList()
            )
        }

        private fun inspectVideoPayload(pkt: UdpRtpReorderBuffer.BufferedRtpPacket) {
            if (pkt.payloadLength <= 0) return
            val b0 = pkt.payload[0].toInt() and 0x1F
            if (b0 == VideoCodecUtils.NAL_IDR_SLICE.toInt()) {
                // Single-NAL IDR
                if (inIdrFrame) finalizeIdr()
                idrCount++
                totalIdrPackets += 1
                if (1 > maxIdrPackets) maxIdrPackets = 1
                idrTimestampsMs.add(pkt.arrivalMs)
            } else if (b0 == VideoCodecUtils.NAL_FU_A.toInt() && pkt.payloadLength >= 2) {
                val b1 = pkt.payload[1].toInt()
                val fragType = b1 and 0x1F
                val isStart = (b1 and 0x80) != 0
                val isEnd = (b1 and 0x40) != 0 || pkt.header.marker == 1
                if (fragType == VideoCodecUtils.NAL_IDR_SLICE.toInt()) {
                    if (isStart) {
                        if (inIdrFrame) finalizeIdr()
                        inIdrFrame = true
                        currentIdrPackets = 1
                        idrTimestampsMs.add(pkt.arrivalMs)
                    } else if (inIdrFrame) {
                        currentIdrPackets++
                    }
                    if (isEnd && inIdrFrame) {
                        finalizeIdr()
                    }
                } else if (inIdrFrame) {
                    finalizeIdr()
                }
            } else if (inIdrFrame && b0 != VideoCodecUtils.NAL_SPS.toInt() && b0 != VideoCodecUtils.NAL_PPS.toInt()) {
                finalizeIdr()
            }
        }

        private fun finalizeIdr() {
            inIdrFrame = false
            if (currentIdrPackets > 0) {
                idrCount++
                totalIdrPackets += currentIdrPackets
                if (currentIdrPackets > maxIdrPackets) maxIdrPackets = currentIdrPackets
                currentIdrPackets = 0
            }
        }
    }

    /**
     * Mem-parse SDP dari respons RTSP DESCRIBE untuk mengetahui codec, payload type, dan track control URL.
     */
    fun parseSdpSummary(sdpBody: String): SdpSummary {
        var currentMedia = ""
        var videoPt = 96
        var videoCodec = "unknown"
        var videoControl: String? = null
        var audioCodec: String? = null
        val interesting = mutableListOf<String>()

        for (rawLine in sdpBody.lines()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("m=")) {
                interesting.add(line)
                val parts = line.substring(2).split(" ")
                currentMedia = parts.firstOrNull()?.lowercase(Locale.US).orEmpty()
                if (currentMedia == "video" && parts.size >= 4) {
                    videoPt = parts[3].toIntOrNull() ?: 96
                }
            } else if (line.startsWith("a=rtpmap:")) {
                interesting.add(line)
                val value = line.substring("a=rtpmap:".length)
                val spaceIdx = value.indexOf(' ')
                if (spaceIdx > 0) {
                    val pt = value.substring(0, spaceIdx).toIntOrNull()
                    val codec = value.substring(spaceIdx + 1).trim()
                    if (currentMedia == "video") {
                        if (pt != null) videoPt = pt
                        videoCodec = codec
                    } else if (currentMedia == "audio") {
                        audioCodec = codec
                    }
                }
            } else if (line.startsWith("a=control:")) {
                val ctrl = line.substring("a=control:".length).trim()
                if (currentMedia == "video" && videoControl == null) {
                    videoControl = ctrl
                }
                if (currentMedia.isNotEmpty()) interesting.add("[$currentMedia] $line")
            } else if (line.startsWith("b=")) {
                interesting.add("[$currentMedia] $line")
            }
        }
        return SdpSummary(
            videoPayloadType = videoPt,
            videoCodec = videoCodec,
            videoControl = videoControl,
            audioCodec = audioCodec,
            sdpLines = interesting
        )
    }

    /**
     * Menjalankan seluruh rangkaian diagnostik kamera MS2 secara aman di Dispatchers.IO
     * dan mengembalikan laporan teks terstruktur yang siap disalin / di-screenshot.
     */
    suspend fun runFullDiagnostics(
        context: Context,
        onProgress: (String) -> Unit = {}
    ): String = withContext(Dispatchers.IO) {
        val sb = StringBuilder()
        val camNet = WifiMonitor.findCameraWifiNetwork(context)

        sb.appendLine("=== DIAGNOSTIK STREAM KAMERA MS2 ===")
        sb.appendLine("Perangkat : ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE} / API ${Build.VERSION.SDK_INT})")
        sb.appendLine("Engine    : ${DeviceTypeDetector.getStreamEngineSummary(context)}")
        sb.appendLine("HW Decoder: ${if (DeviceTypeDetector.isHwDecoderEnabled(context)) "ON" else "OFF"}")
        sb.appendLine("Wi-Fi     : ${readWifiDetailedInfo(context)}")
        sb.appendLine("Bluetooth : ${readBluetoothStatus(context)}")
        sb.appendLine("Net Kamera: ${if (camNet != null) "Terdeteksi ($camNet)" else "Tidak terikat khusus (pakai default)"}")
        sb.appendLine()

        // 1. Scan Port TCP Kamera
        onProgress("1/3 Memindai port kamera 192.168.1.1...")
        val openPorts = mutableListOf<Int>()
        for (port in CANDIDATE_PORTS) {
            if (isTcpPortOpen(camNet, CAMERA_HOST, port, 450)) {
                openPorts.add(port)
            }
        }
        sb.appendLine("--- 1. PORT TERBUKA (192.168.1.1) ---")
        if (openPorts.isEmpty()) {
            sb.appendLine("TIDAK ADA port terbuka (pastikan Wi-Fi terhubung ke wifi_camera_MS2_*).")
            return@withContext sb.toString()
        }
        sb.appendLine("Terbuka: ${openPorts.joinToString(", ")}")

        // Cek singkat HTTP jika port 80 atau 8080 terbuka
        for (httpPort in listOf(80, 8080)) {
            if (openPorts.contains(httpPort)) {
                val httpProbe = probeHttpBanner(camNet, CAMERA_HOST, httpPort)
                sb.appendLine("HTTP:$httpPort -> $httpProbe")
            }
        }
        sb.appendLine()

        if (!openPorts.contains(RTSP_PORT)) {
            sb.appendLine("Port RTSP 554 tidak terbuka; hentikan uji RTSP.")
            return@withContext sb.toString()
        }

        // 2. Uji Endpoint RTSP Alternatif (DESCRIBE)
        onProgress("2/3 Mengecek endpoint RTSP alternatif (SD / MJPEG / HD)...")
        sb.appendLine("--- 2. ENDPOINT RTSP (DESCRIBE) ---")
        var defaultSdp: SdpSummary? = null
        var publicMethods = "-"
        for (path in CANDIDATE_RTSP_PATHS) {
            val res = probeRtspDescribe(camNet, CAMERA_HOST, RTSP_PORT, path)
            val icon = if (res.statusCode == 200) "OK" else "NO"
            sb.appendLine("[$icon ${res.statusCode}] $path -> ${res.summary}")
            if (path == DEFAULT_PATH && res.sdp != null) {
                defaultSdp = res.sdp
            }
        }

        // OPTIONS pada stream utama
        publicMethods = probeRtspOptions(camNet, CAMERA_HOST, RTSP_PORT, DEFAULT_PATH)
        sb.appendLine("OPTIONS Public: $publicMethods")
        if (defaultSdp != null) {
            sb.appendLine("SDP Utama:")
            for (line in defaultSdp.sdpLines) {
                sb.appendLine("  $line")
            }
        }
        sb.appendLine()

        // 3. Probe Live RTP UDP 5 Detik pada stream utama (video-only)
        onProgress("3/3 Mengukur packet loss & IDR selama 5 detik (jangan keluar)...")
        sb.appendLine("--- 3. UJI LIVE RTP UDP 5 DETIK (VIDEO ONLY) ---")
        WifiMonitor.acquireLowLatencyWifiLock(context)
        val udpReport = try {
            runUdpRtpProbe(camNet, CAMERA_HOST, RTSP_PORT, DEFAULT_PATH, defaultSdp, 5000L)
        } finally {
            WifiMonitor.releaseLowLatencyWifiLock()
        }
        sb.appendLine(udpReport)

        sb.toString().trimEnd()
    }

    private fun readWifiDetailedInfo(context: Context): String {
        return runCatching {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                ?: return@runCatching "N/A"
            @Suppress("DEPRECATION")
            val info = wm.connectionInfo ?: return@runCatching "N/A"
            val ssid = info.ssid?.trim('"') ?: "?"
            val rssi = info.rssi
            val speed = info.linkSpeed
            val freq = info.frequency
            val band = if (freq >= 5000) "5GHz" else if (freq >= 2400) "2.4GHz" else "?"
            "$ssid | ${rssi}dBm | ${speed}Mbps | ${freq}MHz ($band)"
        }.getOrDefault("N/A")
    }

    private fun readBluetoothStatus(context: Context): String {
        return runCatching {
            val bm = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            val adapter = bm?.adapter ?: return@runCatching "Tidak tersedia"
            if (adapter.isEnabled) "ON (PERINGATAN: bisa mengganggu Wi-Fi 2.4GHz!)" else "OFF"
        }.getOrDefault("Tidak dapat dibaca")
    }

    private fun openBoundTcpSocket(net: Network?, host: String, port: Int, timeoutMs: Int): Socket {
        val sock = net?.socketFactory?.createSocket() ?: Socket()
        sock.connect(InetSocketAddress(host, port), timeoutMs)
        sock.soTimeout = timeoutMs
        return sock
    }

    private fun isTcpPortOpen(net: Network?, host: String, port: Int, timeoutMs: Int): Boolean {
        return runCatching {
            openBoundTcpSocket(net, host, port, timeoutMs).use { true }
        }.getOrDefault(false)
    }

    private fun probeHttpBanner(net: Network?, host: String, port: Int): String {
        val paths = listOf("/?action=stream", "/mjpeg", "/")
        val results = mutableListOf<String>()
        for (p in paths) {
            val status = runCatching {
                openBoundTcpSocket(net, host, port, 700).use { sock ->
                    val req = "GET $p HTTP/1.1\r\nHost: $host\r\nConnection: close\r\n\r\n"
                    sock.getOutputStream().write(req.toByteArray(StandardCharsets.US_ASCII))
                    sock.getOutputStream().flush()
                    val buf = ByteArray(256)
                    val n = sock.getInputStream().read(buf)
                    if (n > 0) {
                        val firstLine = String(buf, 0, n, StandardCharsets.US_ASCII)
                            .lineSequence().firstOrNull()?.trim().orEmpty()
                        "$p=${firstLine.take(40)}"
                    } else {
                        "$p=empty"
                    }
                }
            }.getOrElse { "$p=err" }
            results.add(status)
        }
        return results.joinToString("; ")
    }

    private fun probeRtspOptions(net: Network?, host: String, port: Int, path: String): String {
        return runCatching {
            openBoundTcpSocket(net, host, port, 1200).use { sock ->
                val url = "rtsp://$host:$port$path"
                val out = sock.getOutputStream()
                val inp = BufferedInputStream(sock.getInputStream())
                sendRtspRequest(out, "OPTIONS $url RTSP/1.0\r\nCSeq: 1\r\nUser-Agent: CervexaDiag/1.0\r\n\r\n")
                val resp = readRtspResponse(inp)
                resp.headers["public"] ?: resp.statusLine
            }
        }.getOrElse { "err: ${it.message}" }
    }

    private fun probeRtspDescribe(net: Network?, host: String, port: Int, path: String): EndpointProbeResult {
        return runCatching {
            openBoundTcpSocket(net, host, port, 1200).use { sock ->
                val url = "rtsp://$host:$port$path"
                val out = sock.getOutputStream()
                val inp = BufferedInputStream(sock.getInputStream())
                sendRtspRequest(
                    out,
                    "DESCRIBE $url RTSP/1.0\r\nCSeq: 1\r\nAccept: application/sdp\r\nUser-Agent: CervexaDiag/1.0\r\n\r\n"
                )
                val resp = readRtspResponse(inp)
                if (resp.statusCode == 200) {
                    val sdp = parseSdpSummary(resp.body)
                    val audioPart = sdp.audioCodec?.let { " + Audio:$it" } ?: " (Video only)"
                    EndpointProbeResult(path, 200, "Video:${sdp.videoCodec} (PT=${sdp.videoPayloadType})$audioPart", sdp)
                } else {
                    EndpointProbeResult(path, resp.statusCode, resp.statusLine)
                }
            }
        }.getOrElse {
            EndpointProbeResult(path, -1, "Gagal: ${it.message ?: it.javaClass.simpleName}")
        }
    }

    private fun runUdpRtpProbe(
        net: Network?,
        host: String,
        port: Int,
        path: String,
        cachedSdp: SdpSummary?,
        captureDurationMs: Long
    ): String {
        val url = "rtsp://$host:$port$path"
        var tcpSock: Socket? = null
        var rtpSock: DatagramSocket? = null
        var rtcpSock: DatagramSocket? = null
        var sessionId: String? = null
        try {
            tcpSock = openBoundTcpSocket(net, host, port, 2500)
            val out = tcpSock.getOutputStream()
            val inp = BufferedInputStream(tcpSock.getInputStream())

            // DESCRIBE
            sendRtspRequest(out, "DESCRIBE $url RTSP/1.0\r\nCSeq: 1\r\nAccept: application/sdp\r\nUser-Agent: CervexaDiag/1.0\r\n\r\n")
            val descResp = readRtspResponse(inp)
            if (descResp.statusCode != 200) {
                return "DESCRIBE gagal (${descResp.statusCode}: ${descResp.statusLine})"
            }
            val sdp = parseSdpSummary(descResp.body).takeIf { it.sdpLines.isNotEmpty() } ?: cachedSdp
            val videoPt = sdp?.videoPayloadType ?: 96
            val setupUrl = resolveControlUrl(url, sdp?.videoControl)

            // Open even/odd UDP sockets bound to camera network
            val pair = openBoundEvenOddUdpPair(net)
            rtpSock = pair.first
            rtcpSock = pair.second

            // SETUP video track over UDP
            val transportReq = "RTP/AVP/UDP;unicast;client_port=${rtpSock.localPort}-${rtcpSock.localPort}"
            sendRtspRequest(
                out,
                "SETUP $setupUrl RTSP/1.0\r\nCSeq: 2\r\nTransport: $transportReq\r\nUser-Agent: CervexaDiag/1.0\r\n\r\n"
            )
            val setupResp = readRtspResponse(inp)
            if (setupResp.statusCode != 200) {
                return "SETUP UDP gagal (${setupResp.statusCode}: ${setupResp.statusLine})"
            }
            val rawSession = setupResp.headers["session"].orEmpty()
            sessionId = rawSession.substringBefore(";").trim()
            val setupTransportResp = setupResp.headers["transport"].orEmpty()

            // PLAY
            sendRtspRequest(
                out,
                "PLAY $url RTSP/1.0\r\nCSeq: 3\r\nSession: $sessionId\r\nRange: npt=0.000-\r\nUser-Agent: CervexaDiag/1.0\r\n\r\n"
            )
            val playResp = readRtspResponse(inp)
            if (playResp.statusCode != 200) {
                return "PLAY gagal (${playResp.statusCode}: ${playResp.statusLine})"
            }

            // Capture UDP RTP packets for captureDurationMs
            val analyzer = RtpProbeAnalyzer(videoPayloadType = videoPt, maxReorderPackets = 64, maxReorderWaitMs = 40L)
            val buf = ByteArray(65536)
            val dp = DatagramPacket(buf, buf.size)
            val endAtMs = System.currentTimeMillis() + captureDurationMs

            while (System.currentTimeMillis() < endAtMs) {
                dp.length = buf.size
                try {
                    rtpSock.receive(dp)
                    analyzer.onRawUdpPacket(buf, dp.length, System.currentTimeMillis())
                } catch (_: SocketTimeoutException) {
                    // Continue until capture window ends
                }
            }

            val stats = analyzer.finish(System.currentTimeMillis())
            val outSb = StringBuilder()
            outSb.appendLine("Session   : ${rawSession.ifBlank { "-" }}")
            outSb.appendLine("Transport : ${setupTransportResp.ifBlank { "-" }}")
            outSb.appendLine(
                String.format(
                    Locale.US,
                    "Trafik    : %d pkt | %.2f Mbps | %.1f fps (%d frame) | Non-Video:%d",
                    stats.totalPackets, stats.bitrateMbps, stats.fps, stats.totalFrames, stats.nonVideoPackets
                )
            )
            outSb.appendLine(
                String.format(
                    Locale.US,
                    "Loss UDP  : Raw=%d pkt | Reorder=%d pkt | Hilang Nyata=%d pkt (%.2f%%) | MaxGap=%d",
                    stats.rawDroppedPackets, stats.outOfOrderPackets,
                    stats.afterReorderDroppedPackets, stats.lossPercentAfterReorder, stats.maxBurstGap
                )
            )
            outSb.appendLine(
                "IDR (GOP) : Terdeteksi=${stats.idrCount} | Interval=${if (stats.avgIdrIntervalMs > 0) "${stats.avgIdrIntervalMs}ms" else "-"} | Ukuran=${stats.avgIdrPackets} pkt (max ${stats.maxIdrPackets} pkt)"
            )
            if (stats.sampleGaps.isNotEmpty()) {
                outSb.appendLine("Contoh Gap:")
                for (g in stats.sampleGaps) {
                    outSb.appendLine("  - $g")
                }
            } else {
                outSb.appendLine("Contoh Gap: Tidak ada gap (0 loss selama 5 detik!)")
            }
            return outSb.toString().trimEnd()
        } catch (e: Exception) {
            return "Uji UDP gagal: ${e.message ?: e.javaClass.simpleName}"
        } finally {
            if (tcpSock != null && !sessionId.isNullOrBlank()) {
                runCatching {
                    sendRtspRequest(
                        tcpSock.getOutputStream(),
                        "TEARDOWN $url RTSP/1.0\r\nCSeq: 4\r\nSession: $sessionId\r\nUser-Agent: CervexaDiag/1.0\r\n\r\n"
                    )
                }
            }
            runCatching { rtpSock?.close() }
            runCatching { rtcpSock?.close() }
            runCatching { tcpSock?.close() }
        }
    }

    private fun openBoundEvenOddUdpPair(net: Network?): Pair<DatagramSocket, DatagramSocket> {
        val baseStart = 42000 + (((System.nanoTime() and 0x0FFF).toInt()) * 2)
        for (attempt in 0 until 24) {
            val evenPort = baseStart + (attempt * 2)
            var rtp: DatagramSocket? = null
            var rtcp: DatagramSocket? = null
            try {
                rtp = DatagramSocket(evenPort)
                rtcp = DatagramSocket(evenPort + 1)
                net?.let {
                    runCatching { it.bindSocket(rtp) }
                    runCatching { it.bindSocket(rtcp) }
                }
                rtp.receiveBufferSize = 2 * 1024 * 1024
                rtp.soTimeout = 350
                return Pair(rtp, rtcp)
            } catch (_: Exception) {
                runCatching { rtp?.close() }
                runCatching { rtcp?.close() }
            }
        }
        val rtp = DatagramSocket(0)
        val rtcp = DatagramSocket(0)
        net?.let {
            runCatching { it.bindSocket(rtp) }
            runCatching { it.bindSocket(rtcp) }
        }
        rtp.receiveBufferSize = 2 * 1024 * 1024
        rtp.soTimeout = 350
        return Pair(rtp, rtcp)
    }

    private fun resolveControlUrl(baseUrl: String, control: String?): String {
        if (control.isNullOrBlank() || control == "*") return baseUrl
        if (control.startsWith("rtsp://", ignoreCase = true)) return control
        return if (baseUrl.endsWith("/") || control.startsWith("/")) {
            baseUrl.trimEnd('/') + "/" + control.trimStart('/')
        } else {
            "$baseUrl/$control"
        }
    }

    private fun sendRtspRequest(out: OutputStream, request: String) {
        out.write(request.toByteArray(StandardCharsets.US_ASCII))
        out.flush()
    }

    private fun readRtspResponse(inp: InputStream): RtspResponse {
        val headerBuf = ByteArrayOutputStream()
        var matched = 0
        val delim = byteArrayOf('\r'.code.toByte(), '\n'.code.toByte(), '\r'.code.toByte(), '\n'.code.toByte())
        while (headerBuf.size() < 16384) {
            val b = inp.read()
            if (b < 0) break
            headerBuf.write(b)
            matched = if (b.toByte() == delim[matched]) matched + 1 else if (b.toByte() == delim[0]) 1 else 0
            if (matched == delim.size) break
        }
        val headerText = headerBuf.toString(StandardCharsets.US_ASCII.name())
        val lines = headerText.split("\r\n").filter { it.isNotEmpty() }
        val statusLine = lines.firstOrNull().orEmpty()
        val statusCode = statusLine.split(" ").getOrNull(1)?.toIntOrNull() ?: -1
        val headers = LinkedHashMap<String, String>()
        for (i in 1 until lines.size) {
            val colon = lines[i].indexOf(':')
            if (colon > 0) {
                val k = lines[i].substring(0, colon).trim().lowercase(Locale.US)
                val v = lines[i].substring(colon + 1).trim()
                headers[k] = v
            }
        }
        val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
        val body = if (contentLength in 1..65536) {
            val bodyBytes = ByteArray(contentLength)
            var total = 0
            while (total < contentLength) {
                val n = inp.read(bodyBytes, total, contentLength - total)
                if (n <= 0) break
                total += n
            }
            String(bodyBytes, 0, total, StandardCharsets.US_ASCII)
        } else {
            ""
        }
        return RtspResponse(statusCode, statusLine, headers, body)
    }

    private fun describeNalByte(packet: ByteArray, offset: Int, length: Int): String {
        if (length <= 0 || offset >= packet.size) return "empty"
        val nalType = packet[offset].toInt() and 0x1F
        return when (nalType) {
            5 -> "IDR"
            7 -> "SPS"
            8 -> "PPS"
            1 -> "P-slice"
            28 -> {
                if (length >= 2 && offset + 1 < packet.size) {
                    val fu = packet[offset + 1].toInt()
                    val inner = fu and 0x1F
                    val flag = when {
                        (fu and 0x80) != 0 -> "S"
                        (fu and 0x40) != 0 -> "E"
                        else -> "M"
                    }
                    "FU-A(t=$inner,$flag)"
                } else {
                    "FU-A"
                }
            }
            else -> "NAL($nalType)"
        }
    }
}
