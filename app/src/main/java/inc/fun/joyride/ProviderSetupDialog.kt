package inc.`fun`.joyride

import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import inc.`fun`.joyride.agent.config.ProviderConfig
import inc.`fun`.joyride.agent.config.ProviderConfigStore
import inc.`fun`.joyride.agent.config.ProviderType
import inc.`fun`.joyride.agent.provider.ModelInfo
import inc.`fun`.joyride.agent.provider.ProviderFactory
import inc.`fun`.joyride.art.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Compact dark configuration dialog styled with @style/OptionsDialog (#222225 / #67B3FF),
 * preserving Joyride's exact aesthetic without introducing separate Compose screens or navigation bars.
 */
internal object ProviderSetupDialog {

    private data class ModelChoice(
        val id: String?,
        val label: String
    )

    fun show(
        context: Context,
        store: ProviderConfigStore,
        onSaved: (ProviderConfig) -> Unit
    ): AlertDialog {
        val types = ProviderType.entries
        val initialType = store.activeProviderType()
        var currentType = initialType
        var activeVerifyJob: Job? = null
        var activeFetchJob: Job? = null
        var applyingFields = false
        var currentChoices: List<ModelChoice> = emptyList()
        var selectedModelId: String = store.configFor(initialType).effectiveModel()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dp(20), context.dp(10), context.dp(20), context.dp(8))
        }

        fun fieldLabel(resId: Int) = TextView(context).apply {
            setText(resId)
            setTextColor(0xffa1a1a6.toInt())
            textSize = 13f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(0, context.dp(10), 0, context.dp(4))
        }

        fun selectableRippleBg(): Int {
            val out = TypedValue()
            context.theme.resolveAttribute(android.R.attr.selectableItemBackground, out, true)
            return out.resourceId
        }

        val providerSpinner = Spinner(context).apply {
            minimumHeight = context.dp(48)
            val labels = types.map { context.getString(it.labelRes) }
            adapter = object : ArrayAdapter<String>(context, android.R.layout.simple_spinner_item, labels) {
                override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                    return (super.getView(position, convertView, parent) as TextView).apply {
                        setTextColor(Color.WHITE)
                        textSize = 16f
                        minHeight = context.dp(48)
                        gravity = Gravity.CENTER_VERTICAL
                    }
                }

                override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View {
                    return (super.getDropDownView(position, convertView, parent) as TextView).apply {
                        setBackgroundColor(0xff222225.toInt())
                        setTextColor(Color.WHITE)
                        minHeight = context.dp(48)
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(context.dp(14), context.dp(12), context.dp(14), context.dp(12))
                        textSize = 15f
                    }
                }
            }
            setSelection(types.indexOf(initialType).coerceAtLeast(0))
        }

        val urlLabel = fieldLabel(R.string.base_url_label)
        val urlInput = EditText(context).apply {
            setTextColor(Color.WHITE)
            setHintTextColor(0xff7d7d84.toInt())
            textSize = 15f
            minHeight = context.dp(48)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            isSingleLine = true
        }

        val modelHeaderRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, context.dp(6), 0, 0)
        }
        val modelLabel = TextView(context).apply {
            setText(R.string.model_label)
            setTextColor(0xffa1a1a6.toInt())
            textSize = 13f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        val refreshModelsBtn = TextView(context).apply {
            setText(R.string.refresh_models)
            contentDescription = context.getString(R.string.refresh_models)
            setTextColor(0xff67B3FF.toInt())
            textSize = 13f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            minHeight = context.dp(48)
            minWidth = context.dp(48)
            gravity = Gravity.CENTER_VERTICAL or Gravity.END
            setPadding(context.dp(12), 0, context.dp(4), 0)
            setBackgroundResource(selectableRippleBg())
            isClickable = true
            isFocusable = true
        }
        modelHeaderRow.addView(
            modelLabel,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        modelHeaderRow.addView(
            refreshModelsBtn,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        val modelSpinner = Spinner(context).apply {
            minimumHeight = context.dp(48)
        }

        val customModelInput = EditText(context).apply {
            setTextColor(Color.WHITE)
            setHintTextColor(0xff7d7d84.toInt())
            setHint(R.string.custom_model_hint)
            textSize = 15f
            minHeight = context.dp(48)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            isSingleLine = true
            visibility = View.GONE
        }

        val keyInput = EditText(context).apply {
            setTextColor(Color.WHITE)
            setHintTextColor(0xff7d7d84.toInt())
            textSize = 15f
            minHeight = context.dp(48)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            isSingleLine = true
        }

        val statusRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, context.dp(10), 0, context.dp(2))
            visibility = View.GONE
        }
        val spinner = ProgressBar(context).apply {
            isIndeterminate = true
            visibility = View.GONE
        }
        val statusText = TextView(context).apply {
            textSize = 13f
            setTextColor(0xffffb4ab.toInt())
            setPadding(context.dp(8), 0, 0, 0)
        }
        statusRow.addView(spinner, LinearLayout.LayoutParams(context.dp(18), context.dp(18)))
        statusRow.addView(statusText)

        fun supportsCustomEntry(type: ProviderType): Boolean =
            type == ProviderType.OPENAI_COMPATIBLE || type == ProviderType.LOCAL_SERVER

        fun formatModelLabel(info: ModelInfo): String {
            val dn = info.displayName.trim()
            return if (dn.isNotEmpty() && !dn.equals(info.id, ignoreCase = true)) {
                "$dn (${info.id})"
            } else {
                info.id
            }
        }

        fun updateModelSpinner(
            type: ProviderType,
            liveModels: List<ModelInfo>?,
            cachedIds: List<String>,
            preferredModelId: String
        ) {
            val choices = mutableListOf<ModelChoice>()
            val seenIds = HashSet<String>()

            fun addChoice(id: String, label: String = id) {
                val cleanId = id.trim()
                if (cleanId.isNotEmpty() && seenIds.add(cleanId)) {
                    choices += ModelChoice(cleanId, label)
                }
            }

            if (!liveModels.isNullOrEmpty()) {
                for (m in liveModels) {
                    addChoice(m.id, formatModelLabel(m))
                }
            } else if (cachedIds.isNotEmpty()) {
                for (cached in cachedIds) {
                    addChoice(cached)
                }
            }

            val hasRealModels = choices.isNotEmpty()
            if (!hasRealModels) {
                val hint = if (type.requiresApiKey) {
                    context.getString(R.string.enter_key_for_models)
                } else {
                    context.getString(R.string.custom_model_hint)
                }
                choices += ModelChoice(null, hint)
            }
            if (supportsCustomEntry(type)) {
                choices += ModelChoice(null, context.getString(R.string.custom_model_option))
            }

            currentChoices = choices
            val adapter = object : ArrayAdapter<String>(
                context,
                android.R.layout.simple_spinner_item,
                choices.map { it.label }
            ) {
                override fun isEnabled(position: Int): Boolean {
                    val choice = choices.getOrNull(position) ?: return false
                    return choice.id != null || position == choices.lastIndex && supportsCustomEntry(type)
                }

                override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                    val choice = choices.getOrNull(position)
                    return (super.getView(position, convertView, parent) as TextView).apply {
                        setTextColor(if (choice?.id == null) 0xff8e8e93.toInt() else Color.WHITE)
                        textSize = 15f
                        minHeight = context.dp(48)
                        gravity = Gravity.CENTER_VERTICAL
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    }
                }

                override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View {
                    val choice = choices.getOrNull(position)
                    val isCustomRow = choice?.id == null && supportsCustomEntry(type) && position == choices.lastIndex
                    return (super.getDropDownView(position, convertView, parent) as TextView).apply {
                        setBackgroundColor(0xff222225.toInt())
                        setTextColor(
                            when {
                                isCustomRow -> 0xff67B3FF.toInt()
                                choice?.id == null -> 0xff8e8e93.toInt()
                                else -> Color.WHITE
                            }
                        )
                        minHeight = context.dp(48)
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(context.dp(14), context.dp(12), context.dp(14), context.dp(12))
                        textSize = 15f
                    }
                }
            }

            val wasApplying = applyingFields
            applyingFields = true
            modelSpinner.adapter = adapter
            modelSpinner.isEnabled = hasRealModels || supportsCustomEntry(type)
            val targetIdx = choices.indexOfFirst { it.id != null && it.id == preferredModelId }
                .takeIf { it >= 0 }
                ?: choices.indexOfFirst { it.id != null }.takeIf { it >= 0 }
                ?: 0
            modelSpinner.setSelection(targetIdx)
            val chosen = choices[targetIdx]
            if (chosen.id != null) {
                selectedModelId = chosen.id
                customModelInput.visibility = View.GONE
            } else {
                selectedModelId = ""
                customModelInput.visibility = if (supportsCustomEntry(type)) View.VISIBLE else View.GONE
            }
            applyingFields = wasApplying
        }

        fun showStatus(color: Int, text: String, showSpinner: Boolean = false) {
            statusRow.visibility = View.VISIBLE
            spinner.visibility = if (showSpinner) View.VISIBLE else View.GONE
            statusText.setTextColor(color)
            statusText.text = text
        }

        fun readForm(): ProviderConfig {
            val idx = modelSpinner.selectedItemPosition
            val choice = currentChoices.getOrNull(idx)
            val customModel = if (supportsCustomEntry(currentType)) {
                customModelInput.text?.toString().orEmpty().trim()
            } else {
                ""
            }
            val resolvedModel = when {
                choice?.id != null -> choice.id
                customModel.isNotEmpty() -> customModel
                else -> ""
            }
            return ProviderConfig(
                providerType = currentType,
                modelId = resolvedModel,
                baseUrl = urlInput.text?.toString().orEmpty().trim().ifEmpty { currentType.defaultBaseUrl },
                apiKey = keyInput.text?.toString().orEmpty().trim()
            )
        }

        fun fetchModelsAsync(silent: Boolean, debounceMs: Long = 0L) {
            activeFetchJob?.cancel()
            val draft = readForm()
            if (!draft.isValidUrl()) {
                if (!silent) showStatus(0xffffb4ab.toInt(), "Enter a valid endpoint URL first.")
                return
            }
            if (draft.providerType.requiresApiKey && draft.apiKey.length < 10) {
                if (!silent) showStatus(0xffffb4ab.toInt(), "Enter your ${draft.providerType.vendorDisplayName} API key first.")
                return
            }
            val fetchForType = draft.providerType
            val fetchKey = draft.apiKey
            val fetchUrl = draft.normalizedBaseUrl()
            activeFetchJob = scope.launch {
                if (debounceMs > 0L) delay(debounceMs)
                if (currentType != fetchForType || activeVerifyJob?.isActive == true) return@launch
                showStatus(0xff67B3FF.toInt(), context.getString(R.string.loading_models), showSpinner = true)
                val fetched = runCatching {
                    withContext(Dispatchers.IO) {
                        ProviderFactory.create(draft).listModels()
                    }
                }
                if (currentType != fetchForType || activeVerifyJob?.isActive == true) return@launch
                fetched.onSuccess { models ->
                    if (models.isNotEmpty()) {
                        store.saveCachedModels(fetchForType, fetchKey, fetchUrl, models.map { it.id })
                        updateModelSpinner(fetchForType, models, emptyList(), selectedModelId)
                        showStatus(0xffa1a1a6.toInt(), context.getString(R.string.models_loaded, models.size))
                    } else {
                        updateModelSpinner(fetchForType, emptyList(), emptyList(), "")
                        showStatus(0xffffb4ab.toInt(), "No compatible models were returned for this API key.")
                    }
                }.onFailure { err ->
                    updateModelSpinner(fetchForType, emptyList(), emptyList(), "")
                    if (!silent || fetchKey.isNotEmpty()) {
                        showStatus(0xffffb4ab.toInt(), err.message ?: "Could not load models from this API key.")
                    }
                }
            }
        }

        fun applyTypeFields(type: ProviderType) {
            applyingFields = true
            activeFetchJob?.cancel()
            currentType = type
            val saved = store.configFor(type)
            selectedModelId = saved.effectiveModel()
            val showUrl = type.editableBaseUrlByDefault || saved.normalizedBaseUrl() != type.defaultBaseUrl
            urlLabel.visibility = if (showUrl) View.VISIBLE else View.GONE
            urlInput.visibility = if (showUrl) View.VISIBLE else View.GONE
            urlInput.setText(saved.normalizedBaseUrl())
            urlInput.hint = type.defaultBaseUrl
            customModelInput.setText(if (supportsCustomEntry(type)) selectedModelId else "")
            keyInput.setText(saved.apiKey)
            keyInput.setHint(if (type.requiresApiKey) R.string.api_key_hint else R.string.api_key_optional_hint)
            statusRow.visibility = View.GONE
            val cachedForKey = store.cachedModelsFor(type, saved.apiKey, saved.normalizedBaseUrl())
            updateModelSpinner(type, liveModels = null, cachedIds = cachedForKey, preferredModelId = selectedModelId)
            applyingFields = false

            if (!type.requiresApiKey || saved.apiKey.length >= 16) {
                fetchModelsAsync(silent = true)
            }
        }

        applyTypeFields(initialType)

        providerSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                val chosen = types[position]
                if (chosen != currentType) applyTypeFields(chosen)
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }

        modelSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (applyingFields) return
                val choice = currentChoices.getOrNull(position) ?: return
                if (choice.id != null) {
                    selectedModelId = choice.id
                    customModelInput.visibility = View.GONE
                } else if (supportsCustomEntry(currentType)) {
                    customModelInput.visibility = View.VISIBLE
                    customModelInput.requestFocus()
                }
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }

        refreshModelsBtn.setOnClickListener {
            fetchModelsAsync(silent = false)
        }

        keyInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (applyingFields) return
                val text = s?.toString()?.trim().orEmpty()
                val url = urlInput.text?.toString().orEmpty().trim().ifEmpty { currentType.defaultBaseUrl }
                val cached = store.cachedModelsFor(currentType, text, url)
                updateModelSpinner(currentType, liveModels = null, cachedIds = cached, preferredModelId = selectedModelId)
                if (text.length >= 16) {
                    fetchModelsAsync(silent = true, debounceMs = 400L)
                } else {
                    activeFetchJob?.cancel()
                    statusRow.visibility = View.GONE
                }
            }
        })

        root.addView(fieldLabel(R.string.provider_type_label))
        root.addView(providerSpinner)
        root.addView(urlLabel)
        root.addView(urlInput)
        root.addView(modelHeaderRow)
        root.addView(modelSpinner)
        root.addView(customModelInput)
        root.addView(fieldLabel(R.string.api_key_label))
        root.addView(keyInput)
        root.addView(statusRow)

        val scroller = ScrollView(context).apply { addView(root) }

        val dialog = AlertDialog.Builder(context, R.style.OptionsDialog)
            .setTitle(R.string.provider_setup_title)
            .setView(scroller)
            .setPositiveButton(R.string.test_and_save, null)
            .setNeutralButton(R.string.save_without_test, null)
            .setNegativeButton(android.R.string.cancel, null)
            .create()

        dialog.setOnDismissListener {
            activeFetchJob?.cancel()
            activeVerifyJob?.cancel()
            scope.cancel()
        }

        dialog.setOnShowListener {
            val verifyBtn = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            val saveBtn = dialog.getButton(AlertDialog.BUTTON_NEUTRAL)

            fun showError(message: String) {
                showStatus(0xffffb4ab.toInt(), message, showSpinner = false)
            }

            verifyBtn.setOnClickListener {
                val cfg = readForm()
                if (!cfg.isValidUrl()) {
                    showError("Enter a valid HTTPS endpoint URL (HTTP is permitted for local servers).")
                    return@setOnClickListener
                }
                if (cfg.providerType.requiresApiKey && cfg.apiKey.isEmpty()) {
                    showError("Enter your ${cfg.providerType.vendorDisplayName} API key.")
                    return@setOnClickListener
                }
                activeFetchJob?.cancel()
                activeVerifyJob?.cancel()
                verifyBtn.isEnabled = false
                saveBtn.isEnabled = false
                showStatus(0xff67B3FF.toInt(), context.getString(R.string.testing_connection), showSpinner = true)

                activeVerifyJob = scope.launch {
                    val result = runCatching {
                        var activeCfg = cfg
                        val liveModels = withContext(Dispatchers.IO) {
                            val probeProvider = ProviderFactory.create(
                                if (activeCfg.modelId.isNotBlank()) activeCfg
                                else activeCfg.copy(modelId = activeCfg.providerType.defaultModel)
                            )
                            if (activeCfg.modelId.isBlank()) {
                                val listed = probeProvider.listModels()
                                if (listed.isEmpty()) {
                                    throw inc.`fun`.joyride.agent.provider.ProviderException(
                                        "No compatible models returned by this API key.",
                                        inc.`fun`.joyride.agent.provider.ProviderErrorCategory.MODEL_NOT_FOUND
                                    )
                                }
                                val chosenId = listed.first().id
                                activeCfg = activeCfg.copy(modelId = chosenId)
                                ProviderFactory.create(activeCfg).verifyConnection()
                            } else {
                                probeProvider.verifyConnection()
                            }
                        }
                        activeCfg to liveModels
                    }
                    verifyBtn.isEnabled = true
                    saveBtn.isEnabled = true
                    result.onSuccess { (verifiedCfg, liveModels) ->
                        if (liveModels.isNotEmpty()) {
                            store.saveCachedModels(
                                verifiedCfg.providerType,
                                verifiedCfg.apiKey,
                                verifiedCfg.normalizedBaseUrl(),
                                liveModels.map { it.id }
                            )
                        }
                        store.save(verifiedCfg, markConfigured = true)
                        dialog.dismiss()
                        onSaved(verifiedCfg)
                    }.onFailure { err ->
                        showError(err.message ?: "Verification failed.")
                        if (err is inc.`fun`.joyride.agent.provider.ProviderException &&
                            err.category == inc.`fun`.joyride.agent.provider.ProviderErrorCategory.MODEL_NOT_FOUND
                        ) {
                            scope.launch {
                                val fallbackList = runCatching {
                                    withContext(Dispatchers.IO) {
                                        ProviderFactory.create(cfg.copy(modelId = cfg.providerType.defaultModel)).listModels()
                                    }
                                }.getOrNull()
                                if (!fallbackList.isNullOrEmpty()) {
                                    store.saveCachedModels(
                                        cfg.providerType,
                                        cfg.apiKey,
                                        cfg.normalizedBaseUrl(),
                                        fallbackList.map { it.id }
                                    )
                                    updateModelSpinner(cfg.providerType, fallbackList, emptyList(), selectedModelId)
                                }
                            }
                        }
                    }
                }
            }

            saveBtn.setOnClickListener {
                val cfg = readForm()
                if (!cfg.isValidUrl()) {
                    showError("Enter a valid endpoint URL.")
                    return@setOnClickListener
                }
                if (cfg.providerType.requiresApiKey && cfg.apiKey.isEmpty()) {
                    showError("Enter an API key first.")
                    return@setOnClickListener
                }
                if (cfg.modelId.isBlank()) {
                    showError("Tap Load models first to select a model from your API key.")
                    return@setOnClickListener
                }
                store.save(cfg, markConfigured = true)
                dialog.dismiss()
                onSaved(cfg)
            }
        }

        dialog.show()
        return dialog
    }
}
