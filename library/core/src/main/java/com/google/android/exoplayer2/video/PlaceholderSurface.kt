/*
 * Copyright (C) 2017 The Android Open Source Project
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
package com.google.android.exoplayer2.video

import android.content.Context
import android.graphics.SurfaceTexture
import android.os.Handler
import android.os.HandlerThread
import android.os.Message
import android.view.Surface
import androidx.annotation.RequiresApi
import com.google.android.exoplayer2.util.Assertions
import com.google.android.exoplayer2.util.EGLSurfaceTexture
import com.google.android.exoplayer2.util.EGLSurfaceTexture.Companion.SECURE_MODE_NONE
import com.google.android.exoplayer2.util.EGLSurfaceTexture.Companion.SECURE_MODE_PROTECTED_PBUFFER
import com.google.android.exoplayer2.util.EGLSurfaceTexture.Companion.SECURE_MODE_SURFACELESS_CONTEXT
import com.google.android.exoplayer2.util.GlUtil
import com.google.android.exoplayer2.util.Log

/** A placeholder [Surface]. */
@RequiresApi(17)
class PlaceholderSurface private constructor(
  private val thread: PlaceholderSurfaceThread,
  surfaceTexture: SurfaceTexture,
  @JvmField val secure: Boolean,
) : Surface(surfaceTexture) {

  private var threadReleased: Boolean = false

  override fun release() {
    super.release()
    // The Surface may be released multiple times (explicitly and by Surface.finalize()). The
    // implementation of super.release() has its own deduplication logic. Below we need to
    // deduplicate ourselves. Synchronization is required as we don't control the thread on which
    // Surface.finalize() is called.
    synchronized(thread) {
      if (!threadReleased) {
        thread.release()
        threadReleased = true
      }
    }
  }

  private class PlaceholderSurfaceThread : HandlerThread("ExoPlayer:PlaceholderSurface"), Handler.Callback {

    private var eglSurfaceTexture: EGLSurfaceTexture? = null
    private var handler: Handler? = null
    private var initError: Error? = null
    private var initException: RuntimeException? = null
    private var surface: PlaceholderSurface? = null

    fun init(secureMode: Int): PlaceholderSurface {
      start()
      val handler = Handler(looper, /* callback= */ this)
      this.handler = handler
      eglSurfaceTexture = EGLSurfaceTexture(handler)
      var wasInterrupted = false
      synchronized(this) {
        handler.obtainMessage(MSG_INIT, secureMode, 0).sendToTarget()
        while (surface == null && initException == null && initError == null) {
          try {
            @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
            (this as java.lang.Object).wait()
          } catch (e: InterruptedException) {
            wasInterrupted = true
          }
        }
      }
      if (wasInterrupted) {
        // Restore the interrupted status.
        Thread.currentThread().interrupt()
      }
      val exception = initException
      val error = initError
      if (exception != null) {
        throw exception
      } else if (error != null) {
        throw error
      } else {
        return Assertions.checkNotNull(surface)!!
      }
    }

    fun release() {
      Assertions.checkNotNull(handler)
      handler!!.sendEmptyMessage(MSG_RELEASE)
    }

    override fun handleMessage(msg: Message): Boolean {
      when (msg.what) {
        MSG_INIT -> {
          try {
            initInternal(/* secureMode= */ msg.arg1)
          } catch (e: RuntimeException) {
            Log.e(TAG, "Failed to initialize placeholder surface", e)
            initException = e
          } catch (e: GlUtil.GlException) {
            Log.e(TAG, "Failed to initialize placeholder surface", e)
            initException = IllegalStateException(e)
          } catch (e: Error) {
            Log.e(TAG, "Failed to initialize placeholder surface", e)
            initError = e
          } finally {
            synchronized(this) {
              @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
              (this as java.lang.Object).notify()
            }
          }
          return true
        }
        MSG_RELEASE -> {
          try {
            releaseInternal()
          } catch (e: Throwable) {
            Log.e(TAG, "Failed to release placeholder surface", e)
          } finally {
            quit()
          }
          return true
        }
        else -> return true
      }
    }

    @Throws(GlUtil.GlException::class)
    private fun initInternal(secureMode: Int) {
      Assertions.checkNotNull(eglSurfaceTexture)
      eglSurfaceTexture!!.init(secureMode)
      this.surface =
        PlaceholderSurface(
          this, eglSurfaceTexture!!.surfaceTexture, secureMode != SECURE_MODE_NONE
        )
    }

    private fun releaseInternal() {
      Assertions.checkNotNull(eglSurfaceTexture)
      eglSurfaceTexture!!.release()
    }

    private companion object {
      private const val MSG_INIT = 1
      private const val MSG_RELEASE = 2
    }
  }

  companion object {
    private const val TAG = "PlaceholderSurface"

    private var secureMode: Int = SECURE_MODE_NONE
    private var secureModeInitialized: Boolean = false

    /**
     * Returns whether the device supports secure placeholder surfaces.
     *
     * @param context Any [Context].
     * @return Whether the device supports secure placeholder surfaces.
     */
    @Synchronized
    @JvmStatic
    fun isSecureSupported(context: Context): Boolean {
      if (!secureModeInitialized) {
        secureMode = getSecureMode(context)
        secureModeInitialized = true
      }
      return secureMode != SECURE_MODE_NONE
    }

    /**
     * Returns a newly created placeholder surface. The surface must be released by calling [release]
     * when it's no longer required.
     *
     * <p>Must only be called if [Util.SDK_INT] is 17 or higher.
     *
     * @param context Any [Context].
     * @param secure Whether a secure surface is required. Must only be requested if
     *     [isSecureSupported] returns `true`.
     * @throws IllegalStateException If a secure surface is requested on a device for which
     *     [isSecureSupported] returns `false`.
     */
    @JvmStatic
    fun newInstanceV17(context: Context, secure: Boolean): PlaceholderSurface {
      Assertions.checkState(!secure || isSecureSupported(context))
      val thread = PlaceholderSurfaceThread()
      return thread.init(if (secure) secureMode else SECURE_MODE_NONE)
    }

    private fun getSecureMode(context: Context): Int {
      return if (GlUtil.isProtectedContentExtensionSupported(context)) {
        if (GlUtil.isSurfacelessContextExtensionSupported) {
          SECURE_MODE_SURFACELESS_CONTEXT
        } else {
          // If we can't use surfaceless contexts, we use a protected 1 * 1 pixel buffer surface.
          // This may require support for EXT_protected_surface, but in practice it works on some
          // devices that don't have that extension. See also
          // https://github.com/google/ExoPlayer/issues/3558.
          SECURE_MODE_PROTECTED_PBUFFER
        }
      } else {
        SECURE_MODE_NONE
      }
    }
  }
}
