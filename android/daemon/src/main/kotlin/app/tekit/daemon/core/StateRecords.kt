package app.tekit.daemon.core

import app.tekit.protocol.AppConfig
import app.tekit.protocol.DeployInput
import app.tekit.protocol.DeployPhase
import app.tekit.protocol.DeployRecord
import app.tekit.protocol.DeployStatus
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.ReleaseManifest
import app.tekit.protocol.RpcException
import app.tekit.protocol.UpdateRecord
import app.tekit.protocol.UpdateStatus
import app.tekit.protocol.WireJson
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Encoding and decoding of the two state records, including the one-time translation of the 0.15
 * layout. The current formats are strict wire JSON; the legacy files are read leniently and
 * normalised into the strict types here, the only place that knows the old shapes.
 */
internal object StateRecords {
    /** 0.15 wrote `state/bootstrap.json` with a self app and the same app config. */
    @Serializable
    private data class LegacyBootstrapConfig(
        val version: Int = 0,
        val appConfig: AppConfig = AppConfig(),
    )

    private val legacyJson = Json {
        ignoreUnknownKeys = true
        isLenient = false
    }

    fun decodeDeploy(text: String): DeployRecord {
        val record = try {
            WireJson.json.decodeFromString(DeployRecord.serializer(), text)
        } catch (failure: SerializationException) {
            throw RpcException(ErrorCode.BAD_REQUEST, "invalid deploy record: ${failure.message}", failure)
        } catch (failure: IllegalArgumentException) {
            throw RpcException(ErrorCode.BAD_REQUEST, "invalid deploy record: ${failure.message}", failure)
        }
        if (record.version != DeployRecord.VERSION) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "unsupported deploy record version ${record.version}, expected ${DeployRecord.VERSION}",
            )
        }
        return record
    }

    fun encodeDeploy(record: DeployRecord): String =
        WireJson.json.encodeToString(DeployRecord.serializer(), record) + "\n"

    /**
     * Merges the 0.15 `bootstrap.json` and `state.json` into the single deployment record. The
     * legacy phases collapse into the three phases that are meaningful across the migration.
     */
    fun synthesizeLegacyDeploy(bootstrapText: String?, stateText: String?): DeployRecord {
        val deploy = bootstrapText?.let { text ->
            val config = try {
                legacyJson.decodeFromString(LegacyBootstrapConfig.serializer(), text)
            } catch (failure: SerializationException) {
                throw RpcException(
                    ErrorCode.BAD_REQUEST,
                    "invalid legacy bootstrap.json: ${failure.message}",
                    failure,
                )
            }
            DeployInput(config.appConfig)
        }
        val legacyStatus = stateText?.let { text ->
            try {
                WireJson.json.decodeFromString(DeployStatus.serializer(), text)
            } catch (failure: SerializationException) {
                throw RpcException(
                    ErrorCode.BAD_REQUEST,
                    "invalid legacy state.json: ${failure.message}",
                    failure,
                )
            }
        }
        val status = legacyStatus ?: DeployStatus(DeployPhase.STARTING, "migrated from 0.15", 0)
        return DeployRecord(
            deploy = deploy,
            status = DeployStatus(legacyPhase(status.phase), status.detail, status.updatedAt),
        )
    }

    fun decodeUpdate(text: String): UpdateRecord {
        val record = try {
            WireJson.json.decodeFromString(UpdateRecord.serializer(), text)
        } catch (failure: SerializationException) {
            throw RpcException(ErrorCode.BAD_REQUEST, "invalid update record: ${failure.message}", failure)
        } catch (failure: IllegalArgumentException) {
            throw RpcException(ErrorCode.BAD_REQUEST, "invalid update record: ${failure.message}", failure)
        }
        if (record.version != UpdateRecord.VERSION) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "unsupported update record version ${record.version}, expected ${UpdateRecord.VERSION}",
            )
        }
        return record
    }

    fun encodeUpdate(record: UpdateRecord): String =
        WireJson.json.encodeToString(UpdateRecord.serializer(), record) + "\n"

    /** Wraps the bare `UpdateStatus` that 0.15 kept in `state/update.json`. */
    fun wrapLegacyUpdate(text: String): UpdateRecord {
        val status = try {
            WireJson.json.decodeFromString(UpdateStatus.serializer(), text)
        } catch (failure: SerializationException) {
            throw RpcException(ErrorCode.BAD_REQUEST, "invalid legacy update.json: ${failure.message}", failure)
        }
        return UpdateRecord(status = status)
    }

    fun decodeManifest(text: String): ReleaseManifest = try {
        WireJson.json.decodeFromString(ReleaseManifest.serializer(), text)
    } catch (failure: SerializationException) {
        throw RpcException(ErrorCode.BAD_REQUEST, "invalid version.json: ${failure.message}", failure)
    } catch (failure: IllegalArgumentException) {
        throw RpcException(ErrorCode.BAD_REQUEST, "invalid version.json: ${failure.message}", failure)
    }

    private fun legacyPhase(phase: DeployPhase): DeployPhase = when (phase) {
        DeployPhase.COMPLETE -> DeployPhase.COMPLETE
        DeployPhase.FAILED -> DeployPhase.FAILED
        else -> DeployPhase.STARTING
    }
}
