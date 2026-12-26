package com.smithofbits.voxsmith

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import com.smithofbits.voxsmith.app.VoxLeaseViewModel
import com.smithofbits.voxsmith.app.VoxViewModel
import com.smithofbits.voxsmith.ui.VoxApp
import com.smithofbits.voxsmith.ui.VoxsmithTheme

/** Single activity for Voxsmith. All screens live in Compose under [VoxApp]. */
class MainActivity : ComponentActivity() {
    // Retained across configuration changes by the Activity ViewModelStore; leases VoxOwners.
    private val lease: VoxLeaseViewModel by viewModels()

    internal val voxModel: VoxViewModel
        get() = lease.model

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val viewModel = voxModel
        setContent {
            VoxsmithTheme {
                VoxApp(viewModel)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        lease.onStarted()
    }

    override fun onStop() {
        // Rotation/configuration changes are not backgrounding; real stops update this lease.
        // A pending reservation is cancelled immediately; an active background call continues.
        if (!isChangingConfigurations) {
            lease.onStopped()
        }
        super.onStop()
    }
}
