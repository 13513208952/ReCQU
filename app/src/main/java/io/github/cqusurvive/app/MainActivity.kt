package io.github.cqusurvive.app

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.webkit.CookieManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import io.github.cqusurvive.app.data.local.AppLaunchSettings
import io.github.cqusurvive.app.data.official.CquWebClient
import io.github.cqusurvive.app.data.official.OfficialCampusRepository
import io.github.cqusurvive.app.data.official.WebAuthState
import io.github.cqusurvive.app.ui.CampusApp
import io.github.cqusurvive.app.ui.CampusViewModel
import io.github.cqusurvive.app.ui.theme.CquSurviveTheme
import io.github.cqusurvive.app.widget.TimetableWidgetUpdater
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private var requestedDestination by mutableIntStateOf(HOME_DESTINATION)
    private lateinit var client: CquWebClient
    private lateinit var login: View
    private lateinit var campus: ComposeView
    private lateinit var model: CampusViewModel
    private lateinit var browserBack: OnBackPressedCallback
    private var refresh: Job? = null
    private var initialRefresh = true
    private var awaitingRefresh = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestedDestination = intent.destination()
        enableEdgeToEdge()
        client = CquWebClient(this, lifecycleScope)
        model = ViewModelProvider(this)[CampusViewModel::class.java]
        campus = ComposeView(this).apply {
            id = android.R.id.primary
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent {
                CquSurviveTheme {
                    CampusApp(
                        viewModel = model,
                        requestedDestination = requestedDestination,
                        onRefresh = ::requestRefresh,
                        onConnect = ::showLogin,
                        onUseDemo = {
                            initialRefresh = false
                            awaitingRefresh = false
                            model.useDemoData()
                            client.logout()
                        },
                    )
                }
            }
        }
        login = layoutInflater.inflate(R.layout.activity_official_login, null)
        login.findViewById<FrameLayout>(R.id.web_container).addView(
            client.webView, FrameLayout.LayoutParams(-1, -1),
        )
        val status = login.findViewById<TextView>(R.id.login_status)
        val useSession = login.findViewById<Button>(R.id.use_session)
        login.findViewById<Button>(R.id.browser_back).setOnClickListener { navigateBack() }
        login.findViewById<Button>(R.id.browser_reload).setOnClickListener {
            if (client.webView.url == null) client.startLogin() else client.webView.reload()
        }
        useSession.setOnClickListener {
            if (client.authState.value != WebAuthState.Authenticated) return@setOnClickListener
            CookieManager.getInstance().flush()
            setLoginVisible(false)
            loadCampus(offerLoginOnFailure = false)
        }
        browserBack = object : OnBackPressedCallback(false) {
            override fun handleOnBackPressed() = navigateBack()
        }
        onBackPressedDispatcher.addCallback(this, browserBack)
        setContentView(FrameLayout(this).apply {
            addView(campus, FrameLayout.LayoutParams(-1, -1))
            addView(login, FrameLayout.LayoutParams(-1, -1))
        })
        setLoginVisible(savedInstanceState?.getBoolean(LOGIN_VISIBLE) == true)
        lifecycleScope.launch {
            client.authState.collect { state ->
                status.setText(when (state) {
                    WebAuthState.Idle -> R.string.login_preparing
                    WebAuthState.Loading, WebAuthState.SignInRequired -> R.string.login_instructions
                    WebAuthState.Authenticated -> R.string.login_ready
                    is WebAuthState.Failed -> R.string.login_failed
                })
                useSession.isEnabled = state == WebAuthState.Authenticated
                if (state == WebAuthState.Loading) return@collect
                if (awaitingRefresh) {
                    awaitingRefresh = false
                    if (state == WebAuthState.Authenticated) loadCampus(offerLoginOnFailure = true)
                    else showLogin()
                } else if (state == WebAuthState.Authenticated && initialRefresh && !browserBack.isEnabled) {
                    loadCampus(offerLoginOnFailure = false)
                }
            }
        }
        client.startLogin(savedInstanceState?.getString(WORKSPACE_PATH))
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(LOGIN_VISIBLE, browserBack.isEnabled)
        outState.putString(WORKSPACE_PATH, client.restorablePath())
    }

    override fun onDestroy() {
        refresh?.cancel()
        login.findViewById<FrameLayout>(R.id.web_container).removeView(client.webView)
        client.destroy()
        super.onDestroy()
    }

    private fun requestRefresh() {
        when (client.authState.value) {
            WebAuthState.Loading -> awaitingRefresh = true
            WebAuthState.Authenticated -> loadCampus(offerLoginOnFailure = true)
            else -> showLogin()
        }
    }

    private fun loadCampus(offerLoginOnFailure: Boolean) {
        initialRefresh = false
        refresh = model.refresh(OfficialCampusRepository(client)) {
            if (offerLoginOnFailure) showLogin()
        }
    }

    private fun showLogin() {
        initialRefresh = false
        awaitingRefresh = false
        setLoginVisible(true)
        when (client.authState.value) {
            WebAuthState.Idle, is WebAuthState.Failed -> client.startLogin()
            else -> Unit
        }
    }

    private fun setLoginVisible(visible: Boolean) {
        browserBack.isEnabled = visible
        campus.visibility = if (visible) View.GONE else View.VISIBLE
        login.visibility = if (visible) View.VISIBLE else View.GONE
        refreshDiagnostic { "login_visible=$visible web=${System.identityHashCode(client)}" }
    }

    private fun navigateBack() {
        if (client.webView.canGoBack()) client.webView.goBack() else setLoginVisible(false)
    }

    override fun onStart() {
        super.onStart()
        lifecycleScope.launch { TimetableWidgetUpdater.updateAll(applicationContext) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        requestedDestination = intent.destination()
    }

    private fun Intent.destination(): Int = resolveLaunchDestination(
        explicitDestination = if (hasExtra(EXTRA_DESTINATION)) {
            getIntExtra(EXTRA_DESTINATION, HOME_DESTINATION)
        } else {
            null
        },
        isLauncherLaunch = action == Intent.ACTION_MAIN && hasCategory(Intent.CATEGORY_LAUNCHER),
        preferredDestination = AppLaunchSettings(this@MainActivity).destination().navigationIndex,
    )

    companion object {
        private const val LOGIN_VISIBLE = "login_visible"
        private const val WORKSPACE_PATH = "workspace_path"
        const val EXTRA_DESTINATION = "io.github.cqusurvive.app.extra.DESTINATION"
        const val HOME_DESTINATION = 0
        const val TIMETABLE_DESTINATION = 1
        const val MORE_DESTINATION = 3
    }
}

internal fun resolveLaunchDestination(
    explicitDestination: Int?,
    isLauncherLaunch: Boolean,
    preferredDestination: Int,
): Int = when {
    explicitDestination != null -> explicitDestination
    isLauncherLaunch -> preferredDestination
    else -> MainActivity.HOME_DESTINATION
}.coerceIn(MainActivity.HOME_DESTINATION, MainActivity.MORE_DESTINATION)
