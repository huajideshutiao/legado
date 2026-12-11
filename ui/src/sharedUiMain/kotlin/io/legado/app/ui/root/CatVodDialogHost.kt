// SPDX-License-Identifier: GPL-3.0-only
// Schema/render source: FongMi/TV cdc311120b03c310f8b475ae89108b6e178a052d SpiderDialog.java / QRCode.java.
package io.legado.app.ui.root

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.legado.app.help.compat.CatVodDialogOptions
import io.legado.app.help.compat.CatVodDialogRequests
import io.legado.app.help.image.ImageBitmapLoader
import io.legado.app.ui.compose.component.AlertButton
import io.legado.app.ui.compose.component.AppAlertDialog
import io.legado.app.ui.compose.component.AppCheckbox
import io.legado.app.ui.compose.component.AppDialogSizes
import io.legado.app.ui.compose.component.AppDropdownField
import io.legado.app.ui.compose.component.AppTextButton
import io.legado.app.ui.compose.component.AppTextField
import io.legado.app.ui.compose.theme.AppTheme
import io.legado.app.ui.compose.theme.AppTheme.DesignTokens
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import legado.ui.generated.resources.Res
import legado.ui.generated.resources.cancel
import legado.ui.generated.resources.copy
import legado.ui.generated.resources.dialog_image
import legado.ui.generated.resources.dialog_max_choices
import legado.ui.generated.resources.dialog_max_length
import legado.ui.generated.resources.dialog_min_choices
import legado.ui.generated.resources.dialog_min_length
import legado.ui.generated.resources.dialog_processing
import legado.ui.generated.resources.dialog_required
import legado.ui.generated.resources.ok
import org.jetbrains.compose.resources.stringResource
import kotlin.math.max

/** 应用根独立承载 CatVod Java Dialog；卸载组合时结束所有挂起请求。 */
@Composable
fun CatVodDialogHost() {
    val qrEncoder = remember { catVodQrEncoder() } ?: return
    val presenter = remember { CatVodDialogRequests.Presenter() }
    val requests by presenter.requests.collectAsState()
    DisposableEffect(presenter) {
        CatVodDialogRequests.register(presenter)
        onDispose { CatVodDialogRequests.unregister(presenter) }
    }
    requests.firstOrNull()?.let { request ->
        androidx.compose.runtime.key(request) { CatVodDialogRequestHost(request, qrEncoder) }
    }
}

@Composable
private fun CatVodDialogRequestHost(request: CatVodDialogRequests.Request, qrEncoder: (String) -> CatVodQrMatrix) {
    var options by remember(request) { mutableStateOf(request.options) }
    val errors = remember(request) { mutableStateMapOf<String, String?>() }
    var busyButton by remember(request) { mutableStateOf<String?>(null) }
    var picker by remember(request) { mutableStateOf<CatVodDialogOptions.Input?>(null) }
    val scope = rememberCoroutineScope()
    val okText = stringResource(Res.string.ok)
    val cancelText = stringResource(Res.string.cancel)
    val copyText = stringResource(Res.string.copy)
    val capabilities = LocalPlatformCapabilities.current
    val imageSizePx = with(androidx.compose.ui.platform.LocalDensity.current) { 220.dp.roundToPx() }
    val validations = options.inputs.mapNotNull { input ->
        input.validate()?.let { input.name to validationText(it) }
    }.toMap()

    var image by remember(request) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(request, options.image) {
        if (options.image.isEmpty()) {
            image = null
        } else {
            try {
                val bitmap = ImageBitmapLoader().loadBitmap(
                    options.image, null, null, widthPx = imageSizePx, heightPx = imageSizePx, useBitmapCache = false,
                ) ?: throw IllegalArgumentException("Dialog image could not be decoded")
                image = bitmap
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                request.result.completeExceptionally(error)
            }
        }
    }

    var qrMatrix by remember(request) { mutableStateOf<CatVodQrMatrix?>(null) }
    LaunchedEffect(request) {
        try {
            qrMatrix = options.qrcode?.let { encodeQRCode(qrEncoder, it) }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            request.result.completeExceptionally(error)
        }
    }
    if (options.qrcode != null && qrMatrix == null) return
    val applyOptions: suspend (CatVodDialogOptions) -> Unit = { next ->
        if (next.qrcode != options.qrcode) qrMatrix = next.qrcode?.let { encodeQRCode(qrEncoder, it) }
        options = next
    }
    val onButton: (CatVodDialogOptions.Button) -> Unit = { button ->
        if (busyButton == null) onDialogButton(request, button, options, errors, validations, scope, { busyButton = it }, applyOptions)
    }

    AppAlertDialog(
        onDismissRequest = { request.result.complete(null) },
        title = options.title,
        properties = AppDialogSizes.properties(
            dismissOnBackPress = options.cancelable,
            dismissOnClickOutside = options.cancelable,
        ),
        okButton = options.buttons.getOrNull(0)?.let { button ->
            AlertButton(
                text = if (busyButton == button.id) stringResource(Res.string.dialog_processing) else if (options.defaultButtons) okText else button.label,
                enabled = busyButton == null && button.enabled,
                dismissOnClick = false,
                onClick = { onButton(button) },
            )
        },
        cancelButton = when {
            options.defaultButtons -> AlertButton(
                text = cancelText,
                enabled = busyButton == null,
                dismissOnClick = false,
                onClick = { request.result.complete(null) },
            )
            else -> options.buttons.getOrNull(1)?.let { button ->
                AlertButton(
                    text = if (busyButton == button.id) stringResource(Res.string.dialog_processing) else button.label,
                    enabled = busyButton == null && button.enabled,
                    dismissOnClick = false,
                    onClick = { onButton(button) },
                )
            }
        },
        neutralButton = options.buttons.getOrNull(2)?.let { button ->
            AlertButton(
                text = if (busyButton == button.id) stringResource(Res.string.dialog_processing) else button.label,
                enabled = busyButton == null && button.enabled,
                dismissOnClick = false,
                onClick = { onButton(button) },
            )
        },
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .heightIn(max = AppDialogSizes.textAreaMaxHeight())
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(DesignTokens.spacingDefault),
        ) {
            if (options.message.isNotEmpty()) {
                if (options.copyable) {
                    SelectionContainer { Text(options.message, color = AppTheme.colors.secondaryText) }
                } else {
                    Text(options.message, color = AppTheme.colors.secondaryText)
                }
                if (options.copyable) {
                    AppTextButton(text = copyText, enabled = busyButton == null) {
                        capabilities.copyToClipboard(options.message)
                    }
                }
            }
            qrMatrix?.let { matrix ->
                CatVodQrCode(
                    matrix = matrix,
                    requestedSize = options.qrcodeSize.dp,
                    contentDescription = options.qrcode.orEmpty(),
                    modifier = Modifier.align(Alignment.CenterHorizontally),
                )
            }
            image?.let { bitmap ->
                Image(
                    bitmap = bitmap,
                    contentDescription = stringResource(Res.string.dialog_image),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(220.dp)
                        .clipToBounds(),
                )
            }
            options.inputs.forEach { input ->
                CatVodDialogInput(
                    input = input,
                    error = errors[input.name],
                    enabled = busyButton == null && input.enabled,
                    onValueChange = { value -> options = options.withValue(input.name, value); errors.remove(input.name) },
                    onOpenPicker = { picker = input },
                )
            }
        }
    }

    picker?.let { input ->
        val selectedValues = (options.inputs.first { it.name == input.name }.value as? kotlinx.serialization.json.JsonArray)
            ?.map { (it as kotlinx.serialization.json.JsonPrimitive).content }?.toSet().orEmpty()
        var selected by remember(request, input.name) { mutableStateOf(selectedValues) }
        AppAlertDialog(
            onDismissRequest = { picker = null },
            title = input.label,
            okButton = AlertButton(text = okText) {
                val value = kotlinx.serialization.json.JsonArray(input.choices.filter { it.value in selected }
                    .map { kotlinx.serialization.json.JsonPrimitive(it.value) })
                options = options.withValue(input.name, value)
                errors.remove(input.name)
                picker = null
            },
            cancelButton = AlertButton(text = cancelText) { picker = null },
        ) {
            Column(Modifier.fillMaxWidth().heightIn(max = AppDialogSizes.textAreaMaxHeight()).verticalScroll(rememberScrollState())) {
                input.choices.forEach { choice ->
                    val checked = choice.value in selected
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .toggleable(value = checked, enabled = busyButton == null, role = Role.Checkbox) {
                                selected = if (it) selected + choice.value else selected - choice.value
                            }
                            .padding(vertical = DesignTokens.spacingDefault),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        AppCheckbox(checked = checked, onCheckedChange = null, enabled = busyButton == null)
                        Text(choice.label, color = AppTheme.colors.primaryText, modifier = Modifier.padding(start = DesignTokens.spacingDefault))
                    }
                }
            }
        }
    }
}

@Composable
private fun CatVodDialogInput(
    input: CatVodDialogOptions.Input,
    error: String?,
    enabled: Boolean,
    onValueChange: (kotlinx.serialization.json.JsonElement) -> Unit,
    onOpenPicker: () -> Unit,
) {
    val colors = AppTheme.colors
    val text = when (val value = input.value) {
        is kotlinx.serialization.json.JsonPrimitive -> value.content
        else -> ""
    }
    Column(verticalArrangement = Arrangement.spacedBy(DesignTokens.spacingXs)) {
        when (input.type) {
            "select" -> {
                val selectedIndex = input.choices.indexOfFirst { it.value == text }
                AppDropdownField(
                    options = input.choices.map { it.label },
                    selectedIndex = selectedIndex,
                    onSelect = { index -> onValueChange(kotlinx.serialization.json.JsonPrimitive(input.choices[index].value)) },
                    label = input.label,
                    enabled = enabled,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            "multiselect" -> {
                val selected = (input.value as kotlinx.serialization.json.JsonArray)
                    .map { (it as kotlinx.serialization.json.JsonPrimitive).content }.toSet()
                val summary = input.choices.filter { it.value in selected }.joinToString(", ") { it.label }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(AppTheme.DesignTokens.buttonShape)
                        .background(colors.fillet)
                        .clickable(enabled, onClick = onOpenPicker)
                        .padding(vertical = DesignTokens.spacingDefault),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(input.label, color = colors.secondaryText, fontSize = 12.sp)
                        Text(summary, color = colors.primaryText)
                    }
                    Text("▾", color = colors.secondaryText)
                }
            }
            else -> AppTextField(
                value = text,
                onValueChange = { onValueChange(kotlinx.serialization.json.JsonPrimitive(it)) },
                enabled = enabled,
                label = input.label,
                singleLine = input.type != "textarea",
                minLines = if (input.type == "textarea") 3 else 1,
                isError = !error.isNullOrEmpty(),
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                    keyboardType = when (input.type) {
                        "password" -> KeyboardType.Password
                        "phone" -> KeyboardType.Phone
                        "number" -> KeyboardType.Number
                        else -> KeyboardType.Text
                    },
                ),
                visualTransformation = if (input.type == "password") PasswordVisualTransformation() else VisualTransformation.None,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (input.helperText.isNotEmpty()) {
            Text(input.helperText, color = colors.secondaryText, fontSize = 12.sp)
        }
        error?.takeIf { it.isNotEmpty() }?.let { Text(it, color = DesignTokens.arcoDanger, fontSize = 12.sp) }
    }
}

private fun onDialogButton(
    request: CatVodDialogRequests.Request,
    button: CatVodDialogOptions.Button,
    options: CatVodDialogOptions,
    errors: MutableMap<String, String?>,
    validations: Map<String, String>,
    scope: kotlinx.coroutines.CoroutineScope,
    setBusy: (String?) -> Unit,
    setOptions: suspend (CatVodDialogOptions) -> Unit,
) {
    if (request.result.isCompleted || !button.enabled) return
    errors.clear()
    options.inputs.forEach { input ->
        if (input.enabled && input.name in button.fields) validations[input.name]?.let { errors[input.name] = it }
    }
    if (errors.isNotEmpty()) return
    val event = options.inputEvent(button.id)
    val callback = request.callback
    if (callback == null) {
        request.result.complete(event)
        return
    }
    setBusy(button.id)
    scope.launch {
        try {
            request.trackAction(currentCoroutineContext().job)
            currentCoroutineContext().ensureActive()
            val update = options.applyUpdate(button, callback.invoke(event))
            setOptions(update.options)
            errors.clear()
            update.errors.forEach { (name, message) -> errors[name] = message }
            setBusy(null)
            if (update.close) request.result.complete(update.options.inputEvent(button.id))
        } catch (error: CancellationException) {
            request.result.cancel(error)
            throw error
        } catch (error: Throwable) {
            request.result.completeExceptionally(error)
        } finally {
            if (!request.result.isCompleted) setBusy(null)
        }
    }
}

private suspend fun encodeQRCode(encoder: (String) -> CatVodQrMatrix, content: String): CatVodQrMatrix = try {
    withContext(Dispatchers.Default) { encoder(content) }
} catch (error: CancellationException) {
    throw error
} catch (error: Throwable) {
    throw IllegalArgumentException("Dialog qrcode cannot be encoded", error)
}

@Composable
private fun validationText(validation: CatVodDialogOptions.Validation): String = when (validation.kind) {
    CatVodDialogOptions.Validation.Kind.REQUIRED -> stringResource(Res.string.dialog_required)
    CatVodDialogOptions.Validation.Kind.MIN_LENGTH -> stringResource(Res.string.dialog_min_length, validation.limit)
    CatVodDialogOptions.Validation.Kind.MAX_LENGTH -> stringResource(Res.string.dialog_max_length, validation.limit)
    CatVodDialogOptions.Validation.Kind.MIN_ITEMS -> stringResource(Res.string.dialog_min_choices, validation.limit)
    CatVodDialogOptions.Validation.Kind.MAX_ITEMS -> stringResource(Res.string.dialog_max_choices, validation.limit)
}

@Composable
private fun CatVodQrCode(
    matrix: CatVodQrMatrix,
    requestedSize: androidx.compose.ui.unit.Dp,
    contentDescription: String,
    modifier: Modifier = Modifier,
) {
    val density = androidx.compose.ui.platform.LocalDensity.current
    val width = with(density) { max(requestedSize.toPx(), matrix.width.toFloat()).toDp() }
    val colors = AppTheme.colors
    Canvas(modifier.size(width).semantics { this.contentDescription = contentDescription }) {
        val widthPx = max(size.width, matrix.width.toFloat())
        val module = (widthPx / matrix.width).toInt().coerceAtLeast(1).toFloat()
        val offset = (widthPx - matrix.width * module) / 2f
        val margin = 4
        val modules = matrix.width - 2 * margin
        val start = offset + margin * module
        val end = start + (modules - 7) * module
        val foreground = if (colors.isDark) colors.background else colors.primaryText
        val background = if (colors.isDark) colors.primaryText else colors.background
        val corner = 24.dp.toPx().coerceAtMost(2f * start)
        drawRoundRect(background, cornerRadius = CornerRadius(corner))
        for (y in margin until margin + modules) for (x in margin until margin + modules) {
            if (!matrix.modules[y * matrix.width + x]) continue
            val dx = x - margin
            val dy = y - margin
            val finder = dx < 7 && dy < 7 || dx >= modules - 7 && dy < 7 || dx < 7 && dy >= modules - 7
            if (!finder) drawCircle(foreground, radius = 0.45f * module, center = androidx.compose.ui.geometry.Offset(offset + (x + .5f) * module, offset + (y + .5f) * module))
        }
        drawFinder(start, start, module, foreground, background)
        drawFinder(end, start, module, foreground, background)
        drawFinder(start, end, module, foreground, background)
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawFinder(
    left: Float,
    top: Float,
    module: Float,
    foreground: Color,
    background: Color,
) {
    val edge = 7 * module
    drawRoundRect(foreground, topLeft = androidx.compose.ui.geometry.Offset(left, top), size = androidx.compose.ui.geometry.Size(edge, edge), cornerRadius = CornerRadius(2 * module))
    drawRoundRect(background, topLeft = androidx.compose.ui.geometry.Offset(left + module, top + module), size = androidx.compose.ui.geometry.Size(5 * module, 5 * module), cornerRadius = CornerRadius(module))
    drawRoundRect(foreground, topLeft = androidx.compose.ui.geometry.Offset(left + 2 * module, top + 2 * module), size = androidx.compose.ui.geometry.Size(3 * module, 3 * module), cornerRadius = CornerRadius(module / 2))
}
