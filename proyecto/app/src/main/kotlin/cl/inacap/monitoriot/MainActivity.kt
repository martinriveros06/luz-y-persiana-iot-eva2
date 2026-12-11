package cl.inacap.monitoriot

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.InputFilter
import android.text.InputType
import android.view.View
import android.view.WindowInsets
import android.view.inputmethod.InputMethodManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import cl.inacap.monitoriot.datos.AuthenticatedUser
import cl.inacap.monitoriot.datos.LocalDatabase
import cl.inacap.monitoriot.datos.RegisterOutcome
import cl.inacap.monitoriot.datos.StoredReading
import cl.inacap.monitoriot.datos.UserRole
import java.net.InetAddress
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "persiana-io")
    }
    private val notifications get() = getSystemService(NotificationManager::class.java)
    private val blind = BlindController()
    private val historyDateFormat = SimpleDateFormat("dd-MM HH:mm:ss", Locale.getDefault())

    private lateinit var db: LocalDatabase
    private lateinit var setup: LinearLayout
    private lateinit var dashboard: LinearLayout
    private lateinit var historyCard: LinearLayout
    private lateinit var authSection: LinearLayout
    private lateinit var accountSection: LinearLayout
    private lateinit var connectionSection: LinearLayout
    private lateinit var peerSection: LinearLayout
    private lateinit var panelChoice: RadioButton
    private lateinit var usernameField: EditText
    private lateinit var passwordField: EditText
    private lateinit var loginButton: Button
    private lateinit var registerButton: Button
    private lateinit var authMessage: TextView
    private lateinit var accountLabel: TextView
    private lateinit var addressField: EditText
    private lateinit var codeField: EditText
    private lateinit var permissionText: TextView
    private lateinit var notificationButton: Button
    private lateinit var startButton: Button
    private lateinit var status: TextView
    private lateinit var roleTitle: TextView
    private lateinit var panelSessionLabel: TextView
    private lateinit var addressLabel: TextView
    private lateinit var reading: TextView
    private lateinit var sliderArea: LinearLayout
    private lateinit var slider: SeekBar
    private lateinit var sensorLabel: TextView
    private lateinit var commandArea: LinearLayout
    private lateinit var observerNotice: TextView
    private lateinit var blindLabel: TextView
    private lateinit var modeLabel: TextView
    private lateinit var thresholdLabel: TextView
    private lateinit var thresholdInput: EditText
    private lateinit var commandInputs: List<View>
    private lateinit var manualButtons: List<Button>
    private lateinit var dashboardHistoryButton: Button
    private lateinit var backButton: Button
    private lateinit var historySummary: TextView
    private lateinit var historyList: LinearLayout

    private var session: TcpSession? = null
    private var activeRole = Role.NODE
    private var sessionPeer: InetAddress? = null
    private var sessionCode: CharArray? = null
    private var connected = false
    private var hasConnectedOnce = false
    private var reconnecting = false
    private var pausedByLifecycle = false
    private var reconnectAttempt = 0
    private var latest: BlindState? = null
    private var pending: BlindCommand? = null
    private var lastPeer = 0L
    private var lastReading = 0L
    private var lastSent = -HEARTBEAT_MS
    private var lastSavedReadingElapsed = 0L
    private var confirmationDeadline = 0L
    private var simulatedLight = 50
    private var sensorDemo = SensorDemo.NORMAL
    private var nodeAddress: String? = null
    private var notificationsBlocked = false
    private var currentUser: AuthenticatedUser? = null
    private var authBusy = false
    private var failedAttempts = 0
    private var lockedUntilMs = 0L
    private var statusHolds: ((BlindState) -> Boolean)? = null

    private val verifyingTimeout = Runnable {
        if (session != null && !connected) {
            endSession("El dispositivo no confirmó el código a tiempo.", allowReconnect = true)
        }
    }

    private val reconnectRunnable = Runnable {
        if (!reconnecting || session != null || pausedByLifecycle || isFinishing || isDestroyed) return@Runnable
        openLink(isReconnect = true)
    }

    private val lockoutTicker = object : Runnable {
        override fun run() {
            val seconds = remainingLockoutSeconds()
            if (seconds > 0L) {
                showAuthFeedback("Demasiados intentos. Espera $seconds s.", isError = true)
                main.postDelayed(this, 1_000L)
            } else {
                clearLockoutState()
                showAuthFeedback("", isError = false)
            }
        }
    }

    private val tick = object : Runnable {
        override fun run() {
            val link = session ?: return
            if (!connected) return
            val now = SystemClock.elapsedRealtime()
            val node = activeRole == Role.NODE
            if (node && now - lastPeer > NODE_TIMEOUT_MS) {
                endSession("Sin enlace.", alert = true, allowReconnect = true)
                return
            }
            if (!node && now - lastReading > PANEL_TIMEOUT_MS) {
                endSession("Sin lecturas del nodo. Comprueba la conexión.", alert = true, allowReconnect = true)
                return
            }
            if (pending != null && now > confirmationDeadline) {
                endSession("El nodo no confirmó el comando. Sesión cerrada por seguridad.", alert = true, allowReconnect = true)
                return
            }
            val period = if (node) READING_PERIOD_MS else HEARTBEAT_MS
            if (now - lastSent >= period) {
                if (node) link.send(Message.Reading(blind.snapshot()))
                else link.send(Message.Heartbeat)
                lastSent = now
            }
            main.postDelayed(this, CHECK_PERIOD_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        db = LocalDatabase(this)
        loadLockoutState()
        simulatedLight = savedInstanceState?.getInt("light", 50) ?: 50
        val savedSensor = savedInstanceState?.getInt("sensorDemo", 0) ?: 0
        sensorDemo = SensorDemo.entries.getOrElse(savedSensor) { SensorDemo.NORMAL }
        sampleSimulatedLight()
        val threshold = savedInstanceState?.getInt("threshold", 50) ?: 50
        blind.apply(BlindCommand.Threshold(threshold))
        notifications?.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Alertas IoT", NotificationManager.IMPORTANCE_HIGH),
        )
        createScreen(savedInstanceState?.getBoolean("panel", false) ?: false)
        if (remainingLockoutSeconds() > 0L) main.post(lockoutTicker)
    }

    override fun onStart() {
        super.onStart()
        restoreSessionIfNeeded()
        if (pausedByLifecycle) {
            pausedByLifecycle = false
            val canResume = sessionCode != null && (activeRole == Role.NODE || currentUser != null)
            if (canResume) {
                reconnectAttempt = 0
                openLink(isReconnect = true)
            } else {
                clearSavedSession()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        showNotificationPermission()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt("light", simulatedLight)
        outState.putInt("sensorDemo", sensorDemo.ordinal)
        outState.putInt("threshold", blind.snapshot().threshold)
        outState.putBoolean("panel", selectedRole() == Role.PANEL)
        super.onSaveInstanceState(outState)
    }

    override fun onStop() {
        if (session != null || reconnecting || hasConnectedOnce) {
            pauseSessionForLifecycle()
        }
        super.onStop()
    }

    override fun onDestroy() {
        session?.close()
        session = null
        main.removeCallbacksAndMessages(null)
        ioExecutor.shutdown()
        db.close()
        super.onDestroy()
    }

    private fun createScreen(openPanel: Boolean) {
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(BACKGROUND)
        }
        val page = column().apply { setPadding(dp(22), dp(24), dp(22), dp(26)) }
        scroll.addView(page)
        scroll.setOnApplyWindowInsetsListener { _, insets ->
            if (Build.VERSION.SDK_INT >= 30) {
                val safe = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                val keyboard = insets.getInsets(WindowInsets.Type.ime())
                scroll.setPadding(safe.left, safe.top, safe.right, maxOf(safe.bottom, keyboard.bottom))
            } else {
                applyLegacyInsets(scroll, insets)
            }
            insets
        }
        setContentView(scroll)
        scroll.requestApplyInsets()

        page.addView(label("Luz y persiana", 34, bold = true))
        page.addView(label("Luz relativa y control de una persiana simulada", 15, MUTED))
        status = label("Elige un rol para conectar por Wi-Fi local.", 15, ACCENT).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        page.withSpace(status, 18)

        setup = card()
        page.withSpace(setup, 16)
        setup.addView(label("Conexión", 23, bold = true))
        setup.withSpace(label("Usa dos instancias de Android en la misma red local.", 15, MUTED), 8)

        val rolePicker = RadioGroup(this).apply { orientation = LinearLayout.HORIZONTAL }
        val nodeChoice = radio("Nodo")
        panelChoice = radio("Panel")
        rolePicker.addView(nodeChoice)
        rolePicker.addView(panelChoice)
        rolePicker.check(if (openPanel) panelChoice.id else nodeChoice.id)
        setup.withSpace(rolePicker, 6)

        authSection = column()
        authSection.withSpace(label("Acceso al panel", 18, bold = true), 8)
        authSection.withSpace(
            label("El primer usuario registrado queda como operador; los siguientes, como observadores.", 13, MUTED),
            4,
        )
        val userLabel = label("Usuario", 15, bold = true)
        usernameField = EditText(this).apply {
            id = View.generateViewId()
            hint = "Nombre de usuario"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            isSingleLine = true
            filters = arrayOf(InputFilter.LengthFilter(LocalDatabase.MAX_USERNAME_LEN))
            setTextColor(FOREGROUND)
            setHintTextColor(MUTED)
        }
        userLabel.labelFor = usernameField.id
        authSection.withSpace(userLabel, 8)
        authSection.addView(usernameField)

        val passLabel = label("Contraseña", 15, bold = true)
        passwordField = EditText(this).apply {
            id = View.generateViewId()
            hint = "Mínimo 8 caracteres"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            isSingleLine = true
            isSaveEnabled = false
            setTextColor(FOREGROUND)
            setHintTextColor(MUTED)
        }
        passLabel.labelFor = passwordField.id
        authSection.withSpace(passLabel, 8)
        authSection.addView(passwordField)

        val authButtons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        loginButton = button("Ingresar", primary = true) { submitAuth(register = false) }
        registerButton = button("Crear cuenta") { submitAuth(register = true) }
        authButtons.addView(loginButton, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })
        authButtons.addView(registerButton, LinearLayout.LayoutParams(0, -2, 1f))
        authSection.withSpace(authButtons, 10)

        authMessage = label("", 14, ERROR).apply {
            visibility = View.GONE
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        authSection.withSpace(authMessage, 8)
        setup.withSpace(authSection, 6)

        accountSection = column()
        accountLabel = label("", 15, ACCENT, bold = true)
        accountSection.addView(accountLabel)
        val accountButtons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val setupHistoryButton = button("Ver historial") { openHistory() }
        val logoutButton = button("Cerrar sesión") { logoutUser() }
        accountButtons.addView(setupHistoryButton, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })
        accountButtons.addView(logoutButton, LinearLayout.LayoutParams(0, -2, 1f))
        accountSection.withSpace(accountButtons, 8)
        setup.withSpace(accountSection, 8)

        connectionSection = column()
        val codeLabel = label("Código de vinculación", 15, bold = true)
        codeField = EditText(this).apply {
            id = View.generateViewId()
            hint = "6 dígitos iguales en ambas instancias"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            filters = arrayOf(InputFilter.LengthFilter(6))
            maxLines = 1
            isSaveEnabled = false
            setTextColor(FOREGROUND)
            setHintTextColor(MUTED)
        }
        codeLabel.labelFor = codeField.id
        connectionSection.withSpace(codeLabel, 10)
        connectionSection.addView(codeField)

        peerSection = column()
        addressField = EditText(this).apply {
            id = View.generateViewId()
            hint = "Ejemplo: 10.0.2.16"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            isSingleLine = true
            filters = arrayOf(InputFilter.LengthFilter(15))
            setTextColor(FOREGROUND)
            setHintTextColor(MUTED)
        }
        val peerLabel = label("IPv4 local del nodo", 15, bold = true)
        peerLabel.labelFor = addressField.id
        peerSection.addView(peerLabel)
        peerSection.addView(addressField)
        connectionSection.withSpace(peerSection, 12)

        startButton = button("Iniciar", primary = true, action = ::startSession)
        connectionSection.withSpace(startButton, 10)
        setup.withSpace(connectionSection, 4)

        rolePicker.setOnCheckedChangeListener { _, _ -> showSetupRole() }
        showSetupRole()

        val permissionCard = card()
        setup.withSpace(permissionCard, 16)
        permissionText = label("", 14, MUTED)
        permissionCard.addView(permissionText)
        notificationButton = button("Habilitar notificaciones", action = ::requestNotifications)
        permissionCard.withSpace(notificationButton, 6)

        dashboard = card().apply { visibility = View.GONE }
        page.withSpace(dashboard, 16)
        roleTitle = label("", 24, bold = true)
        dashboard.addView(roleTitle)
        panelSessionLabel = label("", 14, ACCENT)
        dashboard.withSpace(panelSessionLabel, 4)
        addressLabel = label("", 15, MUTED)
        dashboard.withSpace(addressLabel, 4)
        dashboard.withSpace(label("Luz relativa", 15, MUTED), 22)
        reading = label("—", 39, bold = true)
        dashboard.addView(reading)
        sensorLabel = label("", 15, MUTED).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        dashboard.withSpace(sensorLabel, 4)

        sliderArea = column()
        sliderArea.addView(label("Ajustar luz del LDR simulado", 15, MUTED))
        slider = SeekBar(this).apply {
            max = 100
            progress = simulatedLight
            contentDescription = "Luz relativa simulada, de 0 a 100 por ciento"
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                    simulatedLight = progress
                    sampleSimulatedLight()
                    renderDashboard()
                }

                override fun onStartTrackingTouch(seekBar: SeekBar) = Unit

                override fun onStopTrackingTouch(seekBar: SeekBar) {
                    if (connected) session?.send(Message.Reading(blind.snapshot()))
                }
            })
        }
        sliderArea.addView(slider)
        val sensorPicker = Spinner(this).apply {
            id = View.generateViewId()
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_item,
                listOf("Lectura válida", "Sensor ausente", "Lectura fuera de rango"),
            ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
            setSelection(sensorDemo.ordinal)
        }
        val sensorPickerLabel = label("Prueba del sensor", 15, MUTED).apply { labelFor = sensorPicker.id }
        sliderArea.withSpace(sensorPickerLabel, 8)
        sliderArea.addView(sensorPicker, LinearLayout.LayoutParams(-1, dp(48)))
        dashboard.withSpace(sliderArea, 8)

        blindLabel = label("", 17, bold = true).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        dashboard.withSpace(blindLabel, 18)
        modeLabel = label("", 15, MUTED)
        thresholdLabel = label("", 15, MUTED)
        dashboard.withSpace(modeLabel, 4)
        dashboard.withSpace(thresholdLabel, 4)

        commandArea = column()
        observerNotice = label(
            "Tu rol es observador: puedes monitorear y ver el historial, pero no enviar comandos.",
            14,
            ERROR,
        ).apply { visibility = View.GONE }
        commandArea.withSpace(observerNotice, 6)
        val manual = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val open = button("Abrir", primary = true) { sendCommand(BlindCommand.Manual(true)) }
        val close = button("Cerrar") { sendCommand(BlindCommand.Manual(false)) }
        manual.addView(open, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })
        manual.addView(close, LinearLayout.LayoutParams(0, -2, 1f))
        commandArea.withSpace(manual, 6)
        val automatic = button("Volver a automático") { sendCommand(BlindCommand.Automatic) }
        commandArea.withSpace(automatic, 4)
        thresholdInput = EditText(this).apply {
            id = View.generateViewId()
            hint = "10 a 90 %"
            inputType = InputType.TYPE_CLASS_NUMBER
            filters = arrayOf(InputFilter.LengthFilter(2))
            setTextColor(FOREGROUND)
            setHintTextColor(MUTED)
        }
        val newThreshold = label("Nuevo umbral", 15, MUTED).apply { labelFor = thresholdInput.id }
        commandArea.withSpace(newThreshold, 12)
        commandArea.addView(thresholdInput)
        val applyThreshold = button("Cambiar umbral") {
            val threshold = thresholdInput.text.toString().toIntOrNull()
            if (threshold == null || threshold !in 10..90) thresholdInput.error = "Escribe un valor entre 10 y 90."
            else sendCommand(BlindCommand.Threshold(threshold))
        }
        commandArea.addView(applyThreshold)
        manualButtons = listOf(open, close)
        commandInputs = listOf(automatic, thresholdInput, applyThreshold)
        dashboard.withSpace(commandArea, 10)

        dashboardHistoryButton = button("Ver historial") { openHistory() }
        dashboard.withSpace(dashboardHistoryButton, 12)
        backButton = button("Desconectar") { backToSetup() }
        dashboard.withSpace(backButton, 12)

        historyCard = card().apply { visibility = View.GONE }
        page.withSpace(historyCard, 16)
        historyCard.addView(label("Historial de lecturas", 23, bold = true))
        historySummary = label("Cargando historial…", 14, MUTED)
        historyCard.withSpace(historySummary, 6)
        val historyActions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val refreshHistoryButton = button("Actualizar") { loadHistory() }
        val closeHistoryButton = button("Volver", primary = true) { closeHistory() }
        historyActions.addView(refreshHistoryButton, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })
        historyActions.addView(closeHistoryButton, LinearLayout.LayoutParams(0, -2, 1f))
        historyCard.withSpace(historyActions, 10)
        historyList = column()
        historyCard.withSpace(historyList, 12)

        sensorPicker.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit

            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                val selected = SensorDemo.entries[position]
                if (selected == sensorDemo) return
                sensorDemo = selected
                sampleSimulatedLight()
                if (connected && activeRole == Role.NODE) session?.send(Message.Reading(blind.snapshot()))
                renderDashboard()
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun applyLegacyInsets(view: View, insets: WindowInsets) {
        view.setPadding(
            insets.systemWindowInsetLeft,
            insets.systemWindowInsetTop,
            insets.systemWindowInsetRight,
            insets.systemWindowInsetBottom,
        )
    }

    private fun selectedRole(): Role = if (panelChoice.isChecked) Role.PANEL else Role.NODE

    private fun sampleSimulatedLight() {
        val raw = when (sensorDemo) {
            SensorDemo.NORMAL -> simulatedLight
            SensorDemo.ABSENT -> null
            SensorDemo.OUT_OF_RANGE -> 101
        }
        blind.updateSample(raw)
    }

    private fun showSetupRole() {
        val panel = selectedRole() == Role.PANEL
        val user = currentUser
        authSection.visibility = if (panel && user == null) View.VISIBLE else View.GONE
        accountSection.visibility = if (panel && user != null) View.VISIBLE else View.GONE
        connectionSection.visibility = if (!panel || user != null) View.VISIBLE else View.GONE
        peerSection.visibility = if (panel && user != null) View.VISIBLE else View.GONE
        startButton.text = if (panel) "Conectar al nodo" else "Esperar al panel"
        if (user != null) {
            accountLabel.text = "Sesión · ${user.username} (${user.role.label})"
        }
    }

    private fun submitAuth(register: Boolean) {
        if (authBusy) return
        val lockedSeconds = remainingLockoutSeconds()
        if (lockedSeconds > 0L) {
            showAuthFeedback("Demasiados intentos. Espera $lockedSeconds s.", isError = true)
            return
        }
        val username = usernameField.text.toString().trim()
        val rawPassword = passwordField.text
        if (register) {
            if (username.isEmpty() || rawPassword.length < LocalDatabase.MIN_PASSWORD_LEN) {
                showAuthFeedback(
                    "Escribe un usuario y una contraseña de al menos ${LocalDatabase.MIN_PASSWORD_LEN} caracteres.",
                    isError = true,
                )
                return
            }
        } else if (username.isEmpty() || rawPassword.isEmpty()) {
            showAuthFeedback("Escribe usuario y contraseña.", isError = true)
            return
        }

        val password = CharArray(rawPassword.length) { rawPassword[it] }
        rawPassword.clear()
        getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(passwordField.windowToken, 0)
        setAuthBusy(true)
        showAuthFeedback(if (register) "Creando cuenta…" else "Verificando credenciales…", isError = false)

        ioExecutor.execute {
            try {
                if (register) {
                    val outcome = db.register(username, password)
                    main.post {
                        if (isFinishing || isDestroyed) return@post
                        setAuthBusy(false)
                        when (outcome) {
                            is RegisterOutcome.Created -> {
                                clearLockoutState()
                                currentUser = outcome.user
                                showAuthFeedback("", isError = false)
                                status.text = "Cuenta creada: ${outcome.user.username} (${outcome.user.role.label})."
                                showSetupRole()
                            }
                            RegisterOutcome.DuplicateUser ->
                                showAuthFeedback("Ese usuario ya existe.", isError = true)
                            RegisterOutcome.InvalidInput ->
                                showAuthFeedback(
                                    "Escribe un usuario y una contraseña de al menos ${LocalDatabase.MIN_PASSWORD_LEN} caracteres.",
                                    isError = true,
                                )
                        }
                    }
                } else {
                    val authenticated = db.authenticate(username, password)
                    main.post {
                        if (isFinishing || isDestroyed) return@post
                        setAuthBusy(false)
                        if (authenticated != null) {
                            clearLockoutState()
                            currentUser = authenticated
                            showAuthFeedback("", isError = false)
                            status.text = "Sesión iniciada: ${authenticated.username} (${authenticated.role.label})."
                            showSetupRole()
                        } else {
                            registerFailedLogin()
                        }
                    }
                }
            } finally {
                password.fill('\u0000')
            }
        }
    }

    private fun registerFailedLogin() {
        failedAttempts++
        if (failedAttempts >= MAX_LOGIN_ATTEMPTS) {
            lockedUntilMs = System.currentTimeMillis() + LOCKOUT_MS
            saveLockoutState()
            main.removeCallbacks(lockoutTicker)
            main.post(lockoutTicker)
        } else {
            saveLockoutState()
            showAuthFeedback(
                "Usuario o contraseña incorrectos (intento $failedAttempts de $MAX_LOGIN_ATTEMPTS).",
                isError = true,
            )
        }
    }

    private fun logoutUser() {
        pausedByLifecycle = false
        if (session != null || reconnecting) endSession("Sesión cerrada.", allowReconnect = false)
        else clearSavedSession()
        currentUser = null
        codeField.text.clear()
        passwordField.text.clear()
        showAuthFeedback("", isError = false)
        historyCard.visibility = View.GONE
        dashboard.visibility = View.GONE
        setup.visibility = View.VISIBLE
        status.text = "Sesión de usuario cerrada."
        showSetupRole()
        showNotificationPermission()
    }

    private fun setAuthBusy(busy: Boolean) {
        authBusy = busy
        loginButton.isEnabled = !busy
        registerButton.isEnabled = !busy
        loginButton.alpha = if (busy) .55f else 1f
        registerButton.alpha = if (busy) .55f else 1f
    }

    private fun showAuthFeedback(message: String, isError: Boolean) {
        authMessage.text = message
        authMessage.setTextColor(if (isError) ERROR else ACCENT)
        authMessage.visibility = if (message.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun loadLockoutState() {
        val prefs = getSharedPreferences(AUTH_PREFS, MODE_PRIVATE)
        failedAttempts = prefs.getInt(KEY_FAILED_ATTEMPTS, 0)
        lockedUntilMs = prefs.getLong(KEY_LOCKED_UNTIL, 0L)
        if (lockedUntilMs > 0L && remainingLockoutSeconds() == 0L) {
            clearLockoutState()
        }
    }

    private fun saveLockoutState() {
        getSharedPreferences(AUTH_PREFS, MODE_PRIVATE).edit()
            .putInt(KEY_FAILED_ATTEMPTS, failedAttempts)
            .putLong(KEY_LOCKED_UNTIL, lockedUntilMs)
            .apply()
    }

    private fun clearLockoutState() {
        failedAttempts = 0
        lockedUntilMs = 0L
        main.removeCallbacks(lockoutTicker)
        saveLockoutState()
    }

    private fun remainingLockoutSeconds(): Long {
        if (lockedUntilMs <= 0L) return 0L
        val remainingMs = lockedUntilMs - System.currentTimeMillis()
        if (remainingMs <= 0L) return 0L
        val cappedMs = minOf(remainingMs, LOCKOUT_MS)
        return (cappedMs + 999L) / 1_000L
    }

    private fun openHistory() {
        if (currentUser == null) return
        setup.visibility = View.GONE
        dashboard.visibility = View.GONE
        historyCard.visibility = View.VISIBLE
        loadHistory()
    }

    private fun closeHistory() {
        historyCard.visibility = View.GONE
        if (session != null || reconnecting) {
            dashboard.visibility = View.VISIBLE
            renderDashboard()
        } else {
            setup.visibility = View.VISIBLE
            showSetupRole()
        }
    }

    private fun loadHistory() {
        historySummary.text = "Cargando historial…"
        ioExecutor.execute {
            val readings = db.recentReadings(LocalDatabase.DEFAULT_HISTORY_LIMIT)
            val total = db.totalReadings()
            val lastMinute = db.countReadingsSince(System.currentTimeMillis() - 60_000L)
            main.post {
                if (isFinishing || isDestroyed) return@post
                renderHistory(readings, total, lastMinute)
            }
        }
    }

    private fun renderHistory(readings: List<StoredReading>, total: Int, lastMinute: Int) {
        historySummary.text = "Total guardadas: $total · Último minuto: $lastMinute (cada 2 s)"
        historyList.removeAllViews()
        if (readings.isEmpty()) {
            historyList.addView(label("Todavía no hay lecturas guardadas.", 14, MUTED))
            return
        }
        for (item in readings) {
            val timestamp = historyDateFormat.format(Date(item.timestampMs))
            val position = if (item.open) "Abierta (90°)" else "Cerrada (0°)"
            val mode = if (item.automatic) "automático" else "manual"
            val rowText = "$timestamp · Luz ${item.lightPercent} % · Umbral ${item.threshold} % · $position · $mode"
            val row = label(rowText, 13, FOREGROUND).apply {
                setPadding(dp(10), dp(8), dp(10), dp(8))
                background = surface(BUTTON)
            }
            historyList.withSpace(row, 6)
        }
    }

    private fun persistSessionState(code: CharArray) {
        val prefs = getSharedPreferences(SESSION_PREFS, MODE_PRIVATE)
        val user = currentUser
        prefs.edit()
            .putBoolean(KEY_SESSION_ACTIVE, true)
            .putString(KEY_SESSION_ROLE, activeRole.name)
            .putString(KEY_SESSION_PEER, sessionPeer?.hostAddress)
            .putString(KEY_SESSION_CODE, String(code))
            .putString(KEY_SESSION_USER, user?.username)
            .putString(KEY_SESSION_USER_ROLE, user?.role?.name)
            .apply()
    }

    private fun restoreSessionIfNeeded() {
        val prefs = getSharedPreferences(SESSION_PREFS, MODE_PRIVATE)
        if (!prefs.getBoolean(KEY_SESSION_ACTIVE, false)) return
        val role = runCatching { Role.valueOf(prefs.getString(KEY_SESSION_ROLE, "") ?: "") }.getOrNull() ?: return
        val codeStr = prefs.getString(KEY_SESSION_CODE, null)
        if (codeStr == null || codeStr.length != 6 || !codeStr.all { it in '0'..'9' }) return
        val peer = if (role == Role.PANEL) {
            val ip = prefs.getString(KEY_SESSION_PEER, null) ?: return
            TcpSession.localIpv4(ip) ?: return
        } else {
            null
        }
        if (role == Role.PANEL && currentUser == null) {
            val uname = prefs.getString(KEY_SESSION_USER, null)
            val urole = runCatching { UserRole.valueOf(prefs.getString(KEY_SESSION_USER_ROLE, "") ?: "") }.getOrNull()
            if (uname != null && urole != null) {
                currentUser = AuthenticatedUser(uname, urole)
            }
        }
        sessionCode?.fill('\u0000')
        activeRole = role
        sessionPeer = peer
        sessionCode = codeStr.toCharArray()
        hasConnectedOnce = true
        panelChoice.isChecked = (role == Role.PANEL)
        pausedByLifecycle = true
    }

    private fun startSession() {
        if (session != null || reconnecting) return
        val role = selectedRole()
        if (role == Role.PANEL && currentUser == null) {
            showAuthFeedback("Inicia sesión en el panel antes de conectar.", isError = true)
            showSetupRole()
            return
        }
        val peer = if (role == Role.PANEL) TcpSession.localIpv4(addressField.text.toString()) else null
        if (role == Role.PANEL && peer == null) {
            addressField.error = "Introduce una IPv4 local válida."
            return
        }
        val entry = codeField.text
        if (entry.length != 6 || !entry.all { it in '0'..'9' }) {
            codeField.error = "Introduce seis dígitos."
            return
        }
        val code = CharArray(6) { entry[it] }
        entry.clear()
        getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(codeField.windowToken, 0)
        clearSavedSession()
        activeRole = role
        sessionPeer = peer
        sessionCode = code
        lastSavedReadingElapsed = 0L
        persistSessionState(code)
        openLink(isReconnect = false)
    }

    private fun openLink(isReconnect: Boolean) {
        val code = sessionCode?.copyOf() ?: return
        if (activeRole == Role.PANEL && (currentUser == null || sessionPeer == null)) {
            code.fill('\u0000')
            clearSavedSession()
            return
        }
        reconnecting = false
        main.removeCallbacks(reconnectRunnable)
        nodeAddress = if (activeRole == Role.NODE) TcpSession.wifiIpv4() else null
        if (historyCard.visibility != View.VISIBLE) {
            setup.visibility = View.GONE
            dashboard.visibility = View.VISIBLE
        }
        status.text = when {
            isReconnect && reconnectAttempt > 0 && activeRole == Role.PANEL ->
                "Reconectando con el nodo (intento $reconnectAttempt)…"
            isReconnect && activeRole == Role.PANEL ->
                "Reconectando con el nodo…"
            isReconnect && activeRole == Role.NODE ->
                "Reabriendo escucha del nodo…"
            activeRole == Role.NODE ->
                "Preparando la escucha…"
            else ->
                "Buscando el nodo seleccionado…"
        }
        lateinit var link: TcpSession
        link = TcpSession(activeRole, sessionPeer, code) { event ->
            main.post { if (session === link) handleEvent(event) }
        }
        session = link
        renderDashboard()
        link.start()
    }

    private fun handleEvent(event: LinkEvent) {
        when (event) {
            LinkEvent.WaitingForPanel -> status.text = "Nodo listo. Puerto local " + TcpSession.PORT + "."
            LinkEvent.Verifying -> {
                status.text = "Verificando el código en ambas instancias…"
                main.postDelayed(verifyingTimeout, VERIFY_TIMEOUT_MS)
            }
            LinkEvent.Connected -> {
                main.removeCallbacks(verifyingTimeout)
                main.removeCallbacks(reconnectRunnable)
                val wasReconnect = hasConnectedOnce
                connected = true
                hasConnectedOnce = true
                reconnecting = false
                reconnectAttempt = 0
                lastPeer = SystemClock.elapsedRealtime()
                lastReading = lastPeer
                lastSent = -HEARTBEAT_MS
                status.text = if (wasReconnect) "Reconectado por Wi-Fi local" else "Conectado por Wi-Fi local"
                renderDashboard()
                main.post(tick)
            }
            is LinkEvent.Received -> receive(event.message)
            is LinkEvent.Failed -> endSession(event.reason, alert = connected, allowReconnect = event.recoverable)
        }
    }

    private fun receive(message: Message) {
        val valid = when (activeRole) {
            Role.NODE -> message == Message.Heartbeat || message is Message.Command
            Role.PANEL -> message is Message.Reading || message is Message.Confirmed || message is Message.Rejected
        }
        if (!valid) {
            endSession("El dispositivo envió un mensaje incompatible.", alert = true)
            return
        }
        lastPeer = SystemClock.elapsedRealtime()
        when (message) {
            is Message.Reading -> {
                lastReading = lastPeer
                updateReading(message.state)
                if (pending == null && statusHolds?.invoke(message.state) == false) {
                    val fault = message.state.sensorFault
                    statusHolds = { it.sensorFault == fault }
                    status.text = if (fault) "Sin lectura válida. Persiana en posición segura."
                    else "Conectado por Wi-Fi local"
                }
            }
            is Message.Command -> {
                val state = blind.apply(message.value)
                if (state == null) {
                    session?.send(Message.Rejected(message.value, blind.snapshot()))
                } else {
                    session?.send(Message.Confirmed(message.value, state))
                    notifyEvent(1, "Comando aplicado", commandLabel(message.value))
                }
            }
            is Message.Confirmed -> {
                if (pending != message.command || !message.command.isReflectedIn(message.state)) {
                    endSession("Confirmación de actuador inválida.", alert = true)
                    return
                }
                pending = null
                statusHolds = { message.command.isReflectedIn(it) }
                status.text = "Confirmado: " + commandLabel(message.command)
                updateReading(message.state)
            }
            is Message.Rejected -> {
                if (pending != message.command || message.command !is BlindCommand.Manual || !message.state.sensorFault) {
                    endSession("Rechazo de actuador inválido.", alert = true)
                    return
                }
                pending = null
                statusHolds = { it.sensorFault }
                status.text = "Orden manual rechazada. El nodo no tiene una lectura válida."
                updateReading(message.state)
            }
            Message.Heartbeat, Message.Ready -> Unit
        }
        renderDashboard()
    }

    private fun updateReading(state: BlindState) {
        val enteredAlert = state.belowThreshold && latest?.belowThreshold != true
        val enteredSensorFault = state.sensorFault && latest?.sample != state.sample
        latest = state
        if (activeRole == Role.PANEL && state.sample is LightSample.Valid) {
            val nowElapsed = SystemClock.elapsedRealtime()
            if (lastSavedReadingElapsed == 0L || nowElapsed - lastSavedReadingElapsed >= HISTORY_SAVE_INTERVAL_MS) {
                lastSavedReadingElapsed = nowElapsed
                val wallClock = System.currentTimeMillis()
                ioExecutor.execute { db.saveValidReading(state, wallClock) }
            }
        }
        if (enteredAlert) notifyEvent(2, "Luz bajo el umbral", "Luz: " + state.light + " % · Umbral: " + state.threshold + " %")
        if (enteredSensorFault) notifyEvent(4, "Sensor sin lectura válida", "La persiana está cerrada por seguridad.")
    }

    private fun commandLabel(command: BlindCommand): String = when (command) {
        is BlindCommand.Manual -> if (command.open) "abrir persiana" else "cerrar persiana"
        BlindCommand.Automatic -> "modo automático"
        is BlindCommand.Threshold -> "umbral al " + command.percent + " %"
    }

    private fun sendCommand(command: BlindCommand) {
        if (activeRole != Role.PANEL || !connected || pending != null) return
        if (currentUser?.role != UserRole.OPERATOR) {
            status.text = "Tu rol de observador no permite enviar comandos."
            return
        }
        if (command is BlindCommand.Manual && latest?.sensorFault != false) return
        pending = command
        confirmationDeadline = SystemClock.elapsedRealtime() + COMMAND_TIMEOUT_MS
        status.text = "Esperando confirmación del nodo…"
        renderDashboard()
        session?.send(Message.Command(command))
    }

    private fun pauseSessionForLifecycle() {
        val previous = session
        session = null
        connected = false
        reconnecting = false
        pausedByLifecycle = true
        blind.linkLost()
        latest = null
        pending = null
        statusHolds = null
        main.removeCallbacks(tick)
        main.removeCallbacks(verifyingTimeout)
        main.removeCallbacks(reconnectRunnable)
        previous?.close()
        status.text = "Enlace pausado al salir de la pantalla. Se reconectará al volver."
        renderDashboard()
    }

    private fun clearSavedSession() {
        main.removeCallbacks(reconnectRunnable)
        sessionCode?.fill('\u0000')
        sessionCode = null
        sessionPeer = null
        hasConnectedOnce = false
        reconnecting = false
        pausedByLifecycle = false
        reconnectAttempt = 0
        getSharedPreferences(SESSION_PREFS, MODE_PRIVATE).edit().clear().apply()
    }

    private fun reconnectDelayMs(attempt: Int): Long = when (attempt) {
        1 -> 2_000L
        2 -> 3_000L
        3 -> 5_000L
        else -> RECONNECT_MAX_MS
    }

    private fun endSession(reason: String, alert: Boolean = false, allowReconnect: Boolean = false) {
        val previous = session
        session = null
        connected = false
        blind.linkLost()
        latest = null
        pending = null
        statusHolds = null
        main.removeCallbacks(tick)
        main.removeCallbacks(verifyingTimeout)
        main.removeCallbacks(reconnectRunnable)
        previous?.close()
        val outcome = when {
            activeRole != Role.NODE || !alert -> reason
            blind.snapshot().sensorFault -> "$reason La persiana permanece cerrada en modo seguro."
            else -> "$reason La persiana vuelve a automático."
        }
        val shouldReconnect = allowReconnect &&
            hasConnectedOnce &&
            sessionCode != null &&
            !pausedByLifecycle &&
            !isFinishing &&
            !isDestroyed &&
            (activeRole == Role.NODE || currentUser != null)
        if (shouldReconnect) {
            reconnecting = true
            reconnectAttempt++
            val delayMs = reconnectDelayMs(reconnectAttempt)
            val delaySec = delayMs / 1_000L
            status.text = "$outcome Reintentando reconexión en $delaySec s (intento $reconnectAttempt)…"
            main.postDelayed(reconnectRunnable, delayMs)
        } else {
            clearSavedSession()
            status.text = outcome
        }
        if (alert) notifyEvent(3, "Enlace cerrado", outcome)
        renderDashboard()
    }

    private fun backToSetup() {
        pausedByLifecycle = false
        if (session != null || reconnecting) endSession("Sesión cerrada.", allowReconnect = false)
        else clearSavedSession()
        historyCard.visibility = View.GONE
        dashboard.visibility = View.GONE
        setup.visibility = View.VISIBLE
        showSetupRole()
        showNotificationPermission()
    }

    private fun renderDashboard() {
        val node = activeRole == Role.NODE
        val user = currentUser
        val isOperator = user?.role == UserRole.OPERATOR
        roleTitle.text = if (node) "Nodo IoT" else "Panel de control"
        panelSessionLabel.text = if (!node && user != null) "Sesión · ${user.username} (${user.role.label})" else ""
        panelSessionLabel.visibility = if (!node && user != null) View.VISIBLE else View.GONE
        addressLabel.text = nodeAddress?.let { "IPv4 de este nodo · $it" } ?: ""
        addressLabel.visibility = if (node && (session != null || reconnecting) && nodeAddress != null) View.VISIBLE else View.GONE
        val state = if (node) blind.snapshot() else latest
        reading.text = state?.light?.let { it.toString() + " %" } ?: if (state == null) "—" else "Sin lectura"
        sensorLabel.text = when (state?.sample) {
            LightSample.Missing -> "Sensor ausente · persiana en posición segura"
            LightSample.Invalid -> "Lectura fuera de rango · persiana en posición segura"
            is LightSample.Valid, null -> ""
        }
        sensorLabel.visibility = if (sensorLabel.text.isEmpty()) View.GONE else View.VISIBLE
        slider.isEnabled = sensorDemo == SensorDemo.NORMAL
        sliderArea.visibility = if (node) View.VISIBLE else View.GONE
        commandArea.visibility = if (node) View.GONE else View.VISIBLE
        observerNotice.visibility = if (!node && !isOperator) View.VISIBLE else View.GONE
        dashboardHistoryButton.visibility = if (!node && user != null) View.VISIBLE else View.GONE
        blindLabel.text = when {
            state == null -> "Persiana · sin lecturas"
            state.sensorFault -> "Persiana · cerrada (0°)"
            pending != null -> "Persiana · esperando confirmación"
            state.open -> "Persiana · abierta (90°)"
            else -> "Persiana · cerrada (0°)"
        }
        modeLabel.text = "Modo · " + when {
            state == null -> "—"
            state.sensorFault -> "seguro"
            state.automatic -> "automático"
            else -> "manual"
        }
        thresholdLabel.text = "Umbral · " + (state?.let { it.threshold.toString() + " %" } ?: "—")
        val canSend = connected && pending == null && isOperator
        for (input in commandInputs) {
            input.isEnabled = canSend
            input.alpha = if (canSend) 1f else .48f
        }
        val canSendManual = canSend && state?.sensorFault == false
        for (button in manualButtons) {
            button.isEnabled = canSendManual
            button.alpha = if (canSendManual) 1f else .48f
        }
        backButton.text = when {
            session != null -> "Desconectar"
            reconnecting -> "Cancelar reconexión"
            else -> "Volver a conexión"
        }
    }

    private fun canNotify(): Boolean {
        val manager = notifications ?: return false
        return manager.areNotificationsEnabled() &&
            manager.getNotificationChannel(CHANNEL_ID)?.importance != NotificationManager.IMPORTANCE_NONE &&
            (Build.VERSION.SDK_INT < 33 ||
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)
    }

    private fun showNotificationPermission() {
        val enabled = canNotify()
        if (enabled) notificationsBlocked = false
        permissionText.text = when {
            enabled -> "Notificaciones habilitadas."
            notificationsBlocked -> "Android ya no muestra la solicitud. Habilita las notificaciones en los ajustes; la conexión y los mandos funcionan igual."
            else -> "Habilita las notificaciones para evidenciar alertas y comandos."
        }
        notificationButton.text = if (notificationsBlocked) "Abrir ajustes de notificaciones" else "Habilitar notificaciones"
        notificationButton.visibility = if (enabled) View.GONE else View.VISIBLE
    }

    private fun requestNotifications() {
        if (!notificationsBlocked && Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), ASK_NOTIFICATIONS)
        } else {
            startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            })
        }
    }

    @SuppressLint("MissingPermission")
    private fun notifyEvent(id: Int, title: String, body: String) {
        if (!canNotify()) return
        val content = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        try {
            notifications?.notify(
                id,
                Notification.Builder(this, CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_monitor)
                    .setContentTitle(title)
                    .setContentText(body)
                    .setContentIntent(content)
                    .setAutoCancel(true)
                    .build(),
            )
        } catch (_: SecurityException) {
            // A permission can be revoked while a session is running.
        }
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        if (code == ASK_NOTIFICATIONS) {
            if (Build.VERSION.SDK_INT >= 33 && results.firstOrNull() != PackageManager.PERMISSION_GRANTED &&
                !shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)
            ) notificationsBlocked = true
            showNotificationPermission()
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + .5f).toInt()
    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

    private fun card() = column().apply {
        background = surface(SURFACE)
        setPadding(dp(17), dp(16), dp(17), dp(16))
    }

    private fun label(value: String, size: Int, color: Int = FOREGROUND, bold: Boolean = false) =
        TextView(this).apply {
            text = value
            textSize = size.toFloat()
            setTextColor(color)
            if (bold) setTypeface(typeface, Typeface.BOLD)
        }

    private fun radio(value: String) = RadioButton(this).apply {
        id = View.generateViewId()
        text = value
        minHeight = dp(48)
        setTextColor(FOREGROUND)
    }

    private fun button(value: String, primary: Boolean = false, action: () -> Unit) = Button(this).apply {
        text = value
        isAllCaps = false
        textSize = 15f
        minHeight = dp(48)
        setTextColor(if (primary) BACKGROUND else FOREGROUND)
        background = RippleDrawable(
            ColorStateList.valueOf(0x386AFCC2),
            surface(if (primary) ACCENT else BUTTON),
            null,
        )
        setOnClickListener { action() }
    }

    private fun surface(color: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(12).toFloat()
    }

    private fun LinearLayout.withSpace(view: View, top: Int) {
        addView(view, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(top) })
    }

    private enum class SensorDemo { NORMAL, ABSENT, OUT_OF_RANGE }

    companion object {
        private val BACKGROUND = 0xFF101A21.toInt()
        private val SURFACE = 0xFF1C2A32.toInt()
        private val BUTTON = 0xFF2B3C44.toInt()
        private val FOREGROUND = 0xFFF1F6F4.toInt()
        private val MUTED = 0xFFB8C9CC.toInt()
        private val ACCENT = 0xFF74E4B6.toInt()
        private val ERROR = 0xFFFF8A80.toInt()
        private const val AUTH_PREFS = "auth_state"
        private const val KEY_FAILED_ATTEMPTS = "failed_attempts"
        private const val KEY_LOCKED_UNTIL = "locked_until_ms"
        private const val SESSION_PREFS = "active_session"
        private const val KEY_SESSION_ACTIVE = "active"
        private const val KEY_SESSION_ROLE = "role"
        private const val KEY_SESSION_PEER = "peer"
        private const val KEY_SESSION_CODE = "code"
        private const val KEY_SESSION_USER = "user"
        private const val KEY_SESSION_USER_ROLE = "user_role"
        private const val MAX_LOGIN_ATTEMPTS = 5
        private const val LOCKOUT_MS = 30_000L
        private const val HISTORY_SAVE_INTERVAL_MS = 2_000L
        private const val ASK_NOTIFICATIONS = 2
        private const val CHANNEL_ID = "alerts"
        private const val CHECK_PERIOD_MS = 250L
        private const val READING_PERIOD_MS = 1_000L
        private const val HEARTBEAT_MS = 2_000L
        private const val PANEL_TIMEOUT_MS = 3_000L
        private const val NODE_TIMEOUT_MS = 5_000L
        private const val VERIFY_TIMEOUT_MS = 18_000L
        private const val COMMAND_TIMEOUT_MS = 5_000L
        private const val RECONNECT_MAX_MS = 8_000L
    }
}