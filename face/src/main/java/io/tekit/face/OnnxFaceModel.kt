package io.tekit.face

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtException
import ai.onnxruntime.OrtSession
import ai.onnxruntime.providers.NNAPIFlags
import android.os.Build
import android.util.Log
import java.io.File
import java.util.EnumSet

enum class FaceBackend { CPU, NNAPI }

/** Owns a model session and its options. Called by the engine's serialized inference path. */
internal class OnnxFaceModel(
    private val environment: OrtEnvironment,
    private val path: File,
    backend: FaceBackend,
) : AutoCloseable {
    private var nnapi = backend == FaceBackend.NNAPI
    private var loaded = try {
        open(nnapi)
    } catch (failure: OrtException) {
        if (!nnapi) throw failure
        nnapi = false
        logFailure(failure)
        open(false)
    }

    fun run(inputs: Map<String, OnnxTensor>): OrtSession.Result {
        try {
            return loaded.session.run(inputs)
        } catch (failure: OrtException) {
            if (!nnapi) throw failure
            replaceWithCpu()
            logFailure(failure)
            return loaded.session.run(inputs)
        }
    }

    fun fallBackForFrameGaps() {
        if (!nnapi) return
        replaceWithCpu()
        Log.i("TekitFace", "Using CPU for ${path.name} after repeated proximity frame gaps")
    }

    private fun replaceWithCpu() {
        val cpu = open(false)
        val previous = loaded
        loaded = cpu
        nnapi = false
        previous.close()
    }

    private fun logFailure(failure: OrtException) {
        Log.w("TekitFace", "NNAPI failed for ${path.name}; using ONNX Runtime CPU", failure)
    }

    private fun open(withNnapi: Boolean): Loaded {
        val options = OrtSession.SessionOptions()
        try {
            options.setIntraOpNumThreads(2)
            if (withNnapi) {
                if (Build.VERSION.SDK_INT >= 29) options.addNnapi(EnumSet.of(NNAPIFlags.CPU_DISABLED))
                else options.addNnapi()
            }
            return Loaded(environment.createSession(path.absolutePath, options), options)
        } catch (failure: Exception) {
            options.close()
            throw failure
        }
    }

    override fun close() = loaded.close()

    private class Loaded(val session: OrtSession, private val options: OrtSession.SessionOptions) : AutoCloseable {
        override fun close() {
            try {
                session.close()
            } finally {
                options.close()
            }
        }
    }
}
