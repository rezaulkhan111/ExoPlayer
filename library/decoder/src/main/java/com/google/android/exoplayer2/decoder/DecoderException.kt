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
package com.google.android.exoplayer2.decoder

/** Thrown when a [Decoder] error occurs. */
open class DecoderException : Exception {

  /**
   * Creates an instance.
   *
   * @param message The detail message for this exception.
   */
  constructor(message: String?) : super(message)

  /**
   * Creates an instance.
   *
   * @param cause The cause of this exception, or `null`.
   */
  constructor(cause: Throwable?) : super(cause)

  /**
   * Creates an instance.
   *
   * @param message The detail message for this exception.
   * @param cause The cause of this exception, or `null`.
   */
  constructor(message: String?, cause: Throwable?) : super(message, cause)
}
