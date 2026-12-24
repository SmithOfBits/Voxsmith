package com.smithofbits.voxsmith

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.lifecycle.viewmodel.compose.viewModel
import com.smithofbits.voxsmith.app.VoxViewModel
import com.smithofbits.voxsmith.ui.VoxApp
import com.smithofbits.voxsmith.ui.VoxsmithTheme

/** Single activity for Voxsmith. All screens live in Compose under [VoxApp]. */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            VoxsmithTheme {
                val viewModel: VoxViewModel = viewModel()
                VoxApp(viewModel)
            }
        }
    }
}
