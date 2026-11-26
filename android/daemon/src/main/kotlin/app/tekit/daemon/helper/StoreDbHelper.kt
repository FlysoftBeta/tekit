package app.tekit.daemon.helper

/** Process entry for the mdmstore-scoped helper; tekrootd starts it as com.iflytek.mdmstore. */
object StoreDbHelper {
    @JvmStatic
    fun main(args: Array<String>) {
        MdmDbHelper(store = true).run()
    }
}
