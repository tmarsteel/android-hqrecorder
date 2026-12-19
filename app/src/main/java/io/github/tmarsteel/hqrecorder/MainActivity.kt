package io.github.tmarsteel.hqrecorder

import android.os.Bundle
import android.util.Log
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import androidx.navigation.findNavController
import androidx.navigation.ui.AppBarConfiguration
import androidx.navigation.ui.setupActionBarWithNavController
import androidx.navigation.ui.setupWithNavController
import com.google.android.material.bottomnavigation.BottomNavigationView
import io.github.tmarsteel.hqrecorder.databinding.ActivityMainBinding
import io.github.tmarsteel.hqrecorder.library.RecordingStorage
import io.github.tmarsteel.hqrecorder.recording.RecordingConfig
import io.github.tmarsteel.hqrecorder.ui.RecordingConfigViewModel
import io.github.tmarsteel.hqrecorder.util.CoroutinePermissionRequester
import io.github.tmarsteel.hqrecorder.util.GsonInSharedPreferencesDelegate.Companion.gsonInSharedPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.IOException

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding

    private val recordingConfigViewModel: RecordingConfigViewModel by viewModels()

    val coroutinePermissionRequester = CoroutinePermissionRequester(this)

    private val sharedPreferences by lazy {
        getSharedPreferences(javaClass.name, MODE_PRIVATE)
    }
    private var persistentRecordingConfig: RecordingConfig by gsonInSharedPreferences(this::sharedPreferences::get, RecordingConfig.Companion::INITIAL)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        recordingConfigViewModel.config = persistentRecordingConfig

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // the app is drawn edge-to-edge; in landscape, the navigation bar and display cutout are at the sides and
        // would cover content. The app bar and bottom navigation take care of the top and bottom insets themselves.
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val sideInsets = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.updatePadding(left = sideInsets.left, right = sideInsets.right)
            insets.inset(sideInsets.left, 0, sideInsets.right, 0)
        }

        val navView: BottomNavigationView = binding.activityMainBottomNav

        val navController = findNavController(R.id.nav_host_fragment_activity_main)
        // Passing each menu ID as a set of Ids because each
        // menu should be considered as top level destinations.
        val appBarConfiguration = AppBarConfiguration(
            setOf(
                R.id.navigation_record,
                R.id.navigation_recordings,
                R.id.navigation_settings
            )
        )
        setupActionBarWithNavController(navController, appBarConfiguration)
        navView.setupWithNavController(navController)

        // before the next take is recorded, so that takes left behind by a crash are numbered in the right order
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                RecordingStorage.get(applicationContext).tidyUp()
            }
            catch (e: IOException) {
                Log.e(this@MainActivity.javaClass.name, "Failed to tidy up the recordings", e)
            }
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)

        coroutinePermissionRequester.onRequestPermissionsResult(requestCode, permissions, grantResults)
    }

    fun updateRecordingConfig(newValue: RecordingConfig) {
        persistentRecordingConfig = newValue
        recordingConfigViewModel.config = newValue
    }

    override fun onStop() {
        super.onStop()
    }
}