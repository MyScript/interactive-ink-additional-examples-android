/*
 * Copyright (c) MyScript. All rights reserved.
 */
package com.myscript.iink.samples.recognizer

import android.app.Application
import com.myscript.certificate.MyCertificate
import com.myscript.iink.Engine

class IInkApplication : Application() {

    companion object {
        private var engine: Engine? = null

        @Synchronized
        fun getEngine(): Engine? {
            if (engine == null) {
                engine = try {
                    Engine.create(MyCertificate.getBytes())
                } catch (e: Exception) {
                    null
                }
            }
            return engine
        }

        fun close() {
            engine?.close()
            engine = null
        }
    }

    override fun onTerminate() {
        close()
        super.onTerminate()
    }
}
