package com.shilapi.xcertplay.n5relay

import java.io.InputStream
import java.io.OutputStream
import java.io.IOException
import java.net.Socket

/** Acquire all streams before either direction can close the pair. */
internal object RelayDuplex {
    fun run(client: Socket, upstream: Socket) {
        var up: Thread?=null
        var down: Thread?=null
        fun closePair() {
            try { client.close() } catch (_: IOException) { }
            try { upstream.close() } catch (_: IOException) { }
        }
        try {
            val clientIn=client.getInputStream()
            val clientOut=client.getOutputStream()
            val upstreamIn=upstream.getInputStream()
            val upstreamOut=upstream.getOutputStream()
            fun direction(name: String, input: InputStream, output: OutputStream) = Thread({
                try { pump(input,output) }
                catch (_: IOException) { /* EOF/reset/peer close ends this link, not the relay service. */ }
                finally { closePair() }
            },"n5-relay-$name").apply { isDaemon=true; start() }
            up=direction("up",clientIn,upstreamOut)
            down=direction("down",upstreamIn,clientOut)
            up.join();down.join()
        } finally {
            closePair()
            var interrupted=Thread.interrupted()
            for (thread in listOfNotNull(up,down)) {
                thread.interrupt()
                try { thread.join(500) } catch (_: InterruptedException) { interrupted=true }
            }
            if(interrupted) Thread.currentThread().interrupt()
        }
    }
    private fun pump(input: InputStream, output: OutputStream) {
        val buffer=ByteArray(16*1024)
        while(true) {
            val count=input.read(buffer)
            if(count<0) return
            output.write(buffer,0,count)
            output.flush()
        }
    }
}
