package app.tekit.daemon.helper

/** Process entry for the mdmservice-scoped helper; tekrootd starts it as com.iflytek.mdmservice. */
object ServiceDbHelper {
    @JvmStatic
    fun main(args: Array<String>) {
        MdmDbHelper(store = false).run()
    }
}
