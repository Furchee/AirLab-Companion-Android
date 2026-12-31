package com.example.airlabcompanion

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.random.Random

/*
 * AirLab message protocol (from the NAOS framework and AirLab firmware).
 *
 * Every frame, both directions:  [0x01][session: uint16 LE][endpoint][payload]
 *
 * Endpoint 0x00  begin session (session = 0, payload = random token)
 * Endpoint 0x01  settings: 0 + name = get, 1 + name + 0x00 + value = set
 * Endpoint 0x03  files: 1 + path = list, 2 + flags + path = open,
 *                3 + offset + length = read, 5 = close
 * Endpoint 0xFD  system: 0 = status, 1 + password = unlock
 * Endpoint 0xFE  acknowledgement / error code
 * Endpoint 0xA1  AirLab: 1 + since (int64 ms) = read sensor samples
 */

data class Reading(
    val timeMs: Long,
    val co2: Int,            // ppm
    val temperature: Double, // °C
    val humidity: Double,    // % RH
    val voc: Int?,           // gas index
    val nox: Int?,           // gas index
    val pressure: Int,       // hPa, not corrected to sea level
    val pm25: Double?        // µg/m³
)

data class RecordFile(val name: String, val size: Int)

data class Recording(val name: String, val readings: List<Reading>)

private const val DATA_DIR = "/int/data"
private const val HEADER_SIZE = 412
private const val SAMPLE_SIZE = 18

// One 18-byte sample, the same layout live and in saved files.
private fun parseReading(b: ByteBuffer, at: Int, startMs: Long): Reading {
    val voc = b.getShort(at + 10).toInt() and 0x03FF
    val nox = b.getShort(at + 12).toInt() and 0x03FF
    val pm = b.getShort(at + 16).toInt()
    return Reading(
        timeMs = startMs + b.getInt(at),
        co2 = b.getShort(at + 4).toInt(),
        temperature = b.getShort(at + 6) / 100.0,
        humidity = b.getShort(at + 8) / 100.0,
        voc = voc.takeIf { it > 0 },
        nox = nox.takeIf { it > 0 },
        pressure = b.getShort(at + 14).toInt(),
        pm25 = if (pm < 0) null else (pm and 0x3FFF) / 10.0
    )
}

/** Call every method from the same thread. */
class AirLabProtocol(
    private val send: (ByteArray) -> Unit,
    private val onStatus: (String) -> Unit,
    private val onSamples: (List<Reading>) -> Unit,
    private val onSetting: (String, String) -> Unit,
    private val onSettingResult: (String) -> Unit,
    private val password: String = ""
) {
    private enum class State { STOPPED, BEGIN, STATUS, UNLOCK, READING, SETTING, IDLE, LOCKED }

    var onFiles: (List<RecordFile>) -> Unit = {}
    var onProgress: (Float?) -> Unit = {}
    var onRecording: (Recording) -> Unit = {}

    private enum class Kind { SETTING, LIST, DOWNLOAD, CLOCK_GET, CLOCK_ZONE, CLOCK_SET }

    var onClock: (Long) -> Unit = {}       // device time, ms since 1970 UTC
    var onZoneOffset: (Int) -> Unit = {}   // device offset from UTC, seconds
    var onSynced: () -> Unit = {}

    fun readClock() {
        enqueue(Job("clock", null, Kind.CLOCK_GET))
        enqueue(Job("zone", null, Kind.CLOCK_ZONE))
    }

    fun syncClock() = enqueue(Job("clock", null, Kind.CLOCK_SET))

    // For settings: value == null reads, otherwise writes.
    private class Job(val name: String, val value: String?, val kind: Kind = Kind.SETTING, val size: Int = 0)

    private val listed = mutableListOf<RecordFile>()
    private var download = ByteArray(0)
    private var received = 0
    private var closing = false
    private var opened = false
    private val jobs = ArrayDeque<Job>()
    private var job: Job? = null
    private val batch = mutableListOf<Reading>()

    private var state = State.STOPPED
    private var session = 0
    private var token = ByteArray(0)
    private var startMs = 0L
    private var lastSampleMs = 0L
    private var quietTicks = 0

    fun start() {
        if (state == State.SETTING && (job?.kind == Kind.LIST || job?.kind == Kind.DOWNLOAD)) {
            onProgress(null)
            onSettingResult("Transfer stopped. Try again.")
        }
        state = State.BEGIN
        session = 0
        quietTicks = 0
        token = Random.nextBytes(8)
        onStatus("Opening AirLab session...")
        write(0x00, token)
    }

    fun stop() {
        state = State.STOPPED
        lastSampleMs = 0L
        jobs.clear()
        batch.clear()
    }

    /** Call every few seconds: polls for new samples and recovers from silence. */
    fun tick() {
        when (state) {
            State.STOPPED, State.LOCKED -> return
            State.IDLE -> requestSamples()
            else -> if (++quietTicks >= 3) start()
        }
    }

    fun read(name: String) = enqueue(Job(name, null))

    fun write(name: String, value: String) = enqueue(Job(name, value))

    fun listRecordings() = enqueue(Job(DATA_DIR, null, Kind.LIST))

    fun download(file: RecordFile) {
        onProgress(0f)
        enqueue(Job(file.name, null, Kind.DOWNLOAD, file.size))
    }

    private fun enqueue(next: Job) {
        if (state == State.STOPPED || state == State.LOCKED) {
            onProgress(null)
            onSettingResult("Connect to the AirLab first.")
            return
        }
        jobs.add(next)
        if (state == State.IDLE) runNextJob()
    }

    private fun runNextJob() {
        val next = jobs.removeFirstOrNull()
        job = next
        if (next == null) {
            state = State.IDLE
            return
        }
        state = State.SETTING
        quietTicks = 0
        if (next.kind == Kind.CLOCK_GET || next.kind == Kind.CLOCK_ZONE) {
            write(0x09, byteArrayOf(if (next.kind == Kind.CLOCK_GET) 0 else 2))
            return
        }
        if (next.kind == Kind.CLOCK_SET) {
            // The AirLab's own command also updates its hardware clock.
            val command = ByteBuffer.allocate(9).order(ByteOrder.LITTLE_ENDIAN)
            command.put(6).putLong(System.currentTimeMillis())
            write(0xA1, command.array())
            return
        }
        if (next.kind == Kind.LIST) {
            listed.clear()
            file(1, next.name.toByteArray())
            return
        }
        if (next.kind == Kind.DOWNLOAD) {
            download = ByteArray(next.size)
            received = 0
            opened = false
            closing = false
            file(2, byteArrayOf(0) + "$DATA_DIR/${next.name}".toByteArray())
            return
        }
        val body = if (next.value == null) {
            byteArrayOf(0) + next.name.toByteArray()
        } else {
            byteArrayOf(1) + next.name.toByteArray() + byteArrayOf(0) + next.value.toByteArray()
        }
        write(0x01, body)
    }

    private fun file(command: Int, args: ByteArray) = write(0x03, byteArrayOf(command.toByte()) + args)

    private fun readNext() {
        val range = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
        range.putInt(received).putInt(minOf(5000, download.size - received))
        file(3, range.array())
    }

    private fun handleFile(data: ByteArray) {
        val current = job ?: return
        if (data.isEmpty()) return
        val b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)

        when (data[0].toInt()) {
            0 -> endTransfer("The AirLab could not read that (error ${data.getOrNull(1)}).")
            1 -> if (current.kind == Kind.LIST && data.size > 6 && data[1].toInt() == 0) {
                val name = String(data, 6, data.size - 6).trimEnd('\u0000')
                if (name.endsWith(".bin")) listed.add(RecordFile(name, b.getInt(2)))
            }
            2 -> if (current.kind == Kind.DOWNLOAD && data.size > 5) {
                val count = data.size - 5
                // A gap means a packet was lost, so give up rather than show bad data.
                if (b.getInt(1) != received || received + count > download.size) {
                    endTransfer("Part of the file was lost. Try again.")
                    return
                }
                data.copyInto(download, received, 5)
                received += count
                onProgress(received.toFloat() / download.size)
            }
        }
    }

    // An acknowledgement while listing or downloading.
    private fun advance(current: Job) {
        if (current.kind == Kind.CLOCK_SET) {
            // The clock may have moved backwards, so load the samples again.
            lastSampleMs = 0L
            onSynced()
            runNextJob()
        } else if (current.kind == Kind.LIST) {
            onFiles(listed.sortedByDescending { it.name })
            runNextJob()
        } else if (closing) {
            finishDownload(current)
        } else if (!opened) {
            opened = true
            readNext()
        } else if (received < download.size) {
            readNext()
        } else {
            closing = true
            file(5, ByteArray(0))
        }
    }

    private fun finishDownload(current: Job) {
        val b = ByteBuffer.wrap(download).order(ByteOrder.LITTLE_ENDIAN)
        // Header: "ALAB" magic, version 1, file number, start time, marks.
        if (download.size < HEADER_SIZE || b.getInt(0) != 0x42414C41 || b.getShort(4).toInt() != 1) {
            endTransfer("Unsupported recording format.")
            return
        }
        val start = b.getLong(8)
        val readings = (0 until (download.size - HEADER_SIZE) / SAMPLE_SIZE).map {
            parseReading(b, HEADER_SIZE + it * SAMPLE_SIZE, start)
        }
        onProgress(null)
        onRecording(Recording(current.name, readings))
        runNextJob()
    }

    private fun endTransfer(message: String) {
        onProgress(null)
        onSettingResult(message)
        runNextJob()
    }

    fun receive(frame: ByteArray) {
        if (state == State.STOPPED || frame.size < 4 || frame[0] != 1.toByte()) return

        val buffer = ByteBuffer.wrap(frame).order(ByteOrder.LITTLE_ENDIAN)
        val frameSession = buffer.getShort(1).toInt() and 0xFFFF
        val endpoint = frame[3].toInt() and 0xFF
        val data = frame.copyOfRange(4, frame.size)

        if (state == State.BEGIN) {
            if (endpoint == 0x00 && data.contentEquals(token)) {
                session = frameSession
                state = State.STATUS
                quietTicks = 0
                write(0xFD, byteArrayOf(0))
            }
            return
        }

        if (frameSession != session) return
        quietTicks = 0

        when (endpoint) {
            0x01 -> if (state == State.SETTING) {
                job?.let { onSetting(it.name, String(data)) }
                runNextJob()
            }
            0x03 -> if (state == State.SETTING) handleFile(data)
            0x09 -> if (state == State.SETTING) {
                val b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
                if (job?.kind == Kind.CLOCK_GET && data.size == 8) {
                    onClock(b.getLong(0))
                    runNextJob()
                } else if (job?.kind == Kind.CLOCK_ZONE && data.size == 4) {
                    onZoneOffset(b.getInt(0))
                    runNextJob()
                }
            }
            0xFD -> handleSystem(data)
            0xFE -> handleAck(data)
            0xA1 -> handleSample(data)
        }
    }

    private fun handleSystem(data: ByteArray) {
        if (data.size != 1) return

        if (state == State.STATUS) {
            val locked = data[0].toInt() and 1 != 0
            when {
                !locked -> requestSamples()
                password.isNotEmpty() -> {
                    state = State.UNLOCK
                    write(0xFD, byteArrayOf(1) + password.toByteArray())
                }
                else -> fail("AirLab is password protected. Set the password in MainActivity.")
            }
        } else if (state == State.UNLOCK) {
            if (data[0] == 1.toByte()) requestSamples() else fail("Wrong AirLab password.")
        }
    }

    private fun handleAck(data: ByteArray) {
        if (data.size != 1) return

        // A rejected setting should not end the session.
        if (state == State.SETTING) {
            val done = job ?: return
            val ok = data[0].toInt() == 1
            if (done.kind != Kind.SETTING) {
                if (ok) advance(done) else endTransfer("The AirLab rejected that request.")
                return
            }
            if (done.value != null) {
                onSettingResult(if (ok) "Saved ${done.name}." else "Could not save ${done.name}.")
            }
            runNextJob()
            return
        }

        when (val code = data[0].toInt()) {
            1 -> if (state == State.READING) {
                if (batch.isNotEmpty()) onSamples(batch.toList())
                batch.clear()
                onStatus("Connected. Live.")
                runNextJob()
            }
            5 -> fail("AirLab session is locked.")
            else -> fail("AirLab returned error code $code.")
        }
    }

    private fun handleSample(data: ByteArray) {
        if (state != State.READING) return
        val b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)

        // The first reply is the 8-byte start time, the rest are 18-byte samples.
        if (data.size == 8) {
            startMs = b.getLong(0)
            return
        }
        if (data.size != 18) return

        val reading = parseReading(b, 0, startMs)
        lastSampleMs = reading.timeMs
        batch.add(reading)
    }

    private fun requestSamples() {
        state = State.READING
        batch.clear()
        quietTicks = 0
        val since = if (lastSampleMs == 0L) 0L else lastSampleMs + 1
        val command = ByteBuffer.allocate(9).order(ByteOrder.LITTLE_ENDIAN)
        command.put(1).putLong(since)
        write(0xA1, command.array())
    }

    private fun fail(message: String) {
        state = State.LOCKED
        onStatus(message)
    }

    private fun write(endpoint: Int, payload: ByteArray) {
        val frame = ByteBuffer.allocate(4 + payload.size).order(ByteOrder.LITTLE_ENDIAN)
        frame.put(1).putShort(session.toShort()).put(endpoint.toByte()).put(payload)
        send(frame.array())
    }
}