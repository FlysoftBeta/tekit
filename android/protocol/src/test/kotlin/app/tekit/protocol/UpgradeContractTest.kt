package app.tekit.protocol

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The frozen upgrade contract of `docs/upgrade.md`: what one release reads that another release
 * wrote during a self update or a rollback. A failure here means the change breaks updating from
 * (or rolling back to) an already released version; change the contract only by adding new names
 * next to the old ones, never by editing these values.
 */
class UpgradeContractTest {
    @Test
    fun `deployment paths are fixed`() {
        assertEquals("/data/local/tmp/tekit/current", Endpoints.CURRENT_DIR)
        assertEquals("/data/local/tmp/tekit/staging", Endpoints.STAGING_DIR)
        assertEquals("/data/local/tmp/tekit/previous", Endpoints.PREVIOUS_DIR)
        assertEquals("/data/local/tmp/tekit/current/tekit.apk", Endpoints.CURRENT_APK)
        assertEquals("/data/local/tmp/tekit/current/tekrootd", Endpoints.ROOTD_PATH)
        assertEquals("/data/local/tmp/tekit/current/teksystemd", Endpoints.SYSTEMD_SCRIPT)
        assertEquals("/data/local/tmp/tekit/current/version.json", Endpoints.VERSION_PATH)
        assertEquals("/data/local/tmp/tekit/state/update.json", Endpoints.UPDATE_STATE_PATH)
        assertEquals("/data/local/tmp/tekit/state/deploy.json", Endpoints.DEPLOY_STATE_PATH)
        assertEquals("/data/local/tmp/tekit/state/token", Endpoints.TOKEN_PATH)
        assertEquals("/data/local/tmp/tekit/state/backup", Endpoints.STATE_BACKUP_DIR)
        assertEquals("/data/local/tmp/tekit/incoming", Endpoints.INCOMING_DIR)
        assertEquals("/data/local/tmp/tekit/state/deploy-seed.json", Endpoints.DEPLOY_SEED_PATH)
        assertEquals("tekrootd", Endpoints.ROOTD_SOCKET_NAME)
        assertEquals("teksystemd", Endpoints.SYSTEMD_LOCK_NAME)
        assertEquals(0x59, Endpoints.SYSTEMD_YIELD_REQUEST)
        assertEquals(0x41, Endpoints.SYSTEMD_ATTACH_REQUEST)
        assertEquals("sh /data/local/tmp/tekit/current/teksystemd daemon", Endpoints.ENGINEER_DAEMON_COMMAND)
    }

    @Test
    fun `update json is version 1 forever`() {
        assertEquals(1, UpdateRecord.VERSION)
        val record = UpdateRecord(
            status = UpdateStatus(UpdatePhase.INSTALLING_APP, null, 32, "0.16.16", 5),
        )
        val text = """{"version":1,"status":{"phase":"installing_app","detail":null,""" +
            """"versionCode":32,"versionName":"0.16.16","updatedAt":5}}""" + "\n"
        assertEquals(text, UpdateRecord.FORMAT.encode(record))
        assertEquals(StoredRecord.Current(record), UpdateRecord.FORMAT.decode(text))
    }

    @Test
    fun `update phases keep their wire names`() {
        val names = UpdatePhase.entries.map {
            WireJson.json.encodeToString(UpdatePhase.serializer(), it).trim('"')
        }
        assertEquals(
            listOf(
                "idle", "preparing", "switching", "restarting", "installing_app",
                "complete", "failed", "rolling_back", "rolled_back",
            ),
            names,
        )
    }

    @Test
    fun `the release manifest keeps its shape`() {
        val text = """{"versionCode":32,"versionName":"0.16.16","apkMd5":"aa","signature":"bb"}"""
        assertEquals(
            ReleaseManifest(32, "0.16.16", "aa", "bb"),
            WireJson.json.decodeFromString(ReleaseManifest.serializer(), text),
        )
    }

    @Test
    fun `the update RPC surface keeps its names`() {
        assertEquals("systemd.updateBegin", Methods.SystemdUpdateBegin.name)
        assertEquals("systemd.updateWrite", Methods.SystemdUpdateWrite.name)
        assertEquals("systemd.updateCommit", Methods.SystemdUpdateCommit.name)
        assertEquals("systemd.updateStatus", Methods.SystemdUpdateStatus.name)
    }

    /** The old App polls the new daemon's update status through the bridge until it is replaced. */
    @Test
    fun `bridge replies keep their frame shape`() {
        val status = encodeJson(UpdateStatus.serializer(), UpdateStatus(UpdatePhase.COMPLETE, null, 32, "0.16.16", 5))
        assertEquals(
            """{"type":"response","id":0,"result":{"phase":"complete","detail":null,""" +
                """"versionCode":32,"versionName":"0.16.16","updatedAt":5}}""",
            FrameCodec.encode(Frame.Response(0, status)),
        )
        assertEquals(
            """{"type":"failure","id":0,"error":{"code":"unavailable","message":"m"}}""",
            FrameCodec.encode(Frame.Failure(0, RpcError(ErrorCode.UNAVAILABLE, "m"))),
        )
    }
}
