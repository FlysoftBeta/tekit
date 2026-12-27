package app.tekit.install

import android.app.Application
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import app.tekit.TekitApplication

/** Retains a UI attachment across configuration changes. */
internal class InstallViewModel(application: Application) : AndroidViewModel(application) {
    private val operations = (application as TekitApplication).runtime.installOperations
    var session by mutableStateOf<InstallSession?>(null)
        private set

    fun prepare(uri: Uri) {
        if (session == null) session = operations.attach(uri)
    }

    override fun onCleared() {
        session?.detach()
    }
}
