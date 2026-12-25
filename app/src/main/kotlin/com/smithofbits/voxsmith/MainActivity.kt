package com.smithofbits.voxsmith

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import com.smithofbits.voxsmith.app.VoxViewModel
import com.smithofbits.voxsmith.ui.VoxApp
import com.smithofbits.voxsmith.ui.VoxsmithTheme

/** Single activity for Voxsmith. All screens live in Compose under [VoxApp]. */
class MainActivity : ComponentActivity() {
    private val viewModel: VoxViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            VoxsmithTheme {
                VoxApp(viewModel)
            }
        }
    }

    override fun onStop() {
        // Keep the retained call across configuration changes; background, lock, and finish still end it.
        if (!isChangingConfigurations) {
            viewModel.end()
        }
        super.onStop()
    }
}
