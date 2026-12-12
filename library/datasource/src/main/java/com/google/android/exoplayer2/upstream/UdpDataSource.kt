/*
 * Copyright (C) 2016 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.google.android.exoplayer2.upstream

import android.net.Uri
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.PlaybackException
import com.google.android.exoplayer2.util.Assertions.checkNotNull
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.SocketTimeoutException
import kotlin.math.min

/** A UDP [DataSource]. */
class UdpDataSource @JvmOverloads constructor(
    maxPacketSize: Int = DEFAULT_MAX_PACKET_SIZE,
    private val socketTimeoutMillis: Int = DEFAULT_SOCKET_TIMEOUT_MILLIS
) : BaseDataSource(/* isNetwork= */ true) {

  /** Thrown when an error is encountered when trying to read from a [UdpDataSource]. */
  class UdpDataSourceException(
      cause: Throwable?,
      @PlaybackException.ErrorCode errorCode: Int
  ) : DataSourceException(cause, errorCode)

  private val packetBuffer: ByteArray = ByteArray(maxPacketSize)
  private val packet: DatagramPacket = DatagramPacket(packetBuffer, 0, maxPacketSize)

  private var uri: Uri? = null
  private var socket: DatagramSocket? = null
  private var multicastSocket: MulticastSocket? = null
  private var address: InetAddress? = null
  private var opened: Boolean = false

  private var packetRemaining: Int = 0

  /**
   * Returns the local port number opened for the UDP connection, or [UDP_PORT_UNSET] if no
   * connection is open.
   */
  val localPort: Int
    get() {
      val s = socket
      return s?.localPort ?: UDP_PORT_UNSET
    }

  @Throws(UdpDataSourceException::class)
  override fun open(dataSpec: DataSpec?): Long {
    val spec = dataSpec!!
    val dataUri = spec.uri
    uri = dataUri
    val host = checkNotNull(dataUri.host)!!
    val port = dataUri.port
    transferInitializing(spec)
    try {
      val inetAddr = InetAddress.getByName(host)
      address = inetAddr
      val socketAddress = InetSocketAddress(inetAddr, port)
      if (inetAddr.isMulticastAddress) {
        val mSocket = MulticastSocket(socketAddress)
        multicastSocket = mSocket
        mSocket.joinGroup(inetAddr)
        socket = mSocket
      } else {
        socket = DatagramSocket(socketAddress)
      }
      socket!!.soTimeout = socketTimeoutMillis
    } catch (e: SecurityException) {
      throw UdpDataSourceException(e, PlaybackException.ERROR_CODE_IO_NO_PERMISSION)
    } catch (e: IOException) {
      throw UdpDataSourceException(e, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED)
    }

    opened = true
    transferStarted(spec)
    return C.LENGTH_UNSET.toLong()
  }

  @Throws(UdpDataSourceException::class)
  override fun read(buffer: ByteArray?, offset: Int, length: Int): Int {
    if (length == 0) {
      return 0
    }

    if (packetRemaining == 0) {
      // We've read all of the data from the current packet. Get another.
      try {
        checkNotNull(socket)!!.receive(packet)
      } catch (e: SocketTimeoutException) {
        throw UdpDataSourceException(
            e, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT)
      } catch (e: IOException) {
        throw UdpDataSourceException(
            e, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED)
      }
      packetRemaining = packet.length
      bytesTransferred(packetRemaining)
    }

    val packetOffset = packet.length - packetRemaining
    val bytesToRead = min(packetRemaining, length)
    System.arraycopy(packetBuffer, packetOffset, buffer!!, offset, bytesToRead)
    packetRemaining -= bytesToRead
    return bytesToRead
  }

  override fun getUri(): Uri? {
    return uri
  }

  override fun close() {
    uri = null
    if (multicastSocket != null) {
      try {
        multicastSocket!!.leaveGroup(checkNotNull(address)!!)
      } catch (e: IOException) {
        // Do nothing.
      }
      multicastSocket = null
    }
    if (socket != null) {
      socket!!.close()
      socket = null
    }
    address = null
    packetRemaining = 0
    if (opened) {
      opened = false
      transferEnded()
    }
  }

  companion object {
    /** The default maximum datagram packet size, in bytes. */
    const val DEFAULT_MAX_PACKET_SIZE = 2000

    /** The default socket timeout, in milliseconds. */
    const val DEFAULT_SOCKET_TIMEOUT_MILLIS = 8 * 1000

    const val UDP_PORT_UNSET = -1
  }
}
