package io.github.evative7.parley.ui

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.material3.BasicAlertDialog
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.github.evative7.parley.R
import io.github.evative7.parley.asr.AsrService
import io.github.evative7.parley.model.Lang
import io.github.evative7.parley.state.CardCell
import io.github.evative7.parley.state.CardStage
import io.github.evative7.parley.state.CardTranslation
import io.github.evative7.parley.state.CardState
import io.github.evative7.parley.state.ErrorKind
import io.github.evative7.parley.state.LangPair
import io.github.evative7.parley.tts.PlaybackState

@Composable
fun ResultCard(
    card: CardState,
    onCopy: (String) -> Unit,
    onDelete: () -> Unit,
    onRetry: () -> Unit,
    onSpeak: (CardTranslation) -> Unit = {},
    modifier: Modifier = Modifier,
    retryEnabled: Boolean = true,
    onEdit: ((String) -> Unit)? = null,
    shape: Shape = CardShape,
    turn: Turn = Turn.None,
    // Face to face, a side shows only the translation into its own language.
    translations: List<CardTranslation> = card.translations,
    errorLangs: List<Lang> = errorLangs(card, null),
) {
    val motion = MaterialTheme.motionScheme
    TappableCard(
        card, source = card.source, translations = translations,
        onCopy = onCopy, onDelete = onDelete, onSpeak = onSpeak,
        modifier = modifier, turn = turn, onEdit = onEdit, editEnabled = retryEnabled, shape = shape,
    ) {
        Column(
            Modifier
                .animateContentSize(motion.defaultSpatialSpec())
                .padding(start = 18.dp, end = 14.dp, top = 8.dp, bottom = 8.dp),
        ) {
            val waitingForSource = card.source.isEmpty() &&
                (card.stage == CardStage.Listening || card.stage == CardStage.Recognizing)
            if (waitingForSource) {
                SkeletonLines(Modifier.fillMaxWidth())
            } else if (card.source.isNotEmpty()) {
                StreamingText(
                    text = card.source,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Translations(
                translations, streaming = true, speechEnabled = card.stage == CardStage.Done,
                onSpeak = onSpeak,
            )

            ErrorRow(card, errorLangs, onRetry, retryEnabled, belowText = card.source.isNotEmpty() || waitingForSource)
        }
    }
}

/**
 * One side of a card in the landscape transcript: only the text in that side's language. The side that
 * reads the translation gets it large; the speaker's own words stay quiet, as in [ResultCard].
 * Speech translated both ways belongs to neither side, so each gets the whole card: the speech over the
 * translation into its own language.
 * Either side's tap opens the card, turned toward that side's reader by [turn].
 */
@Composable
fun ResultCell(
    card: CardState,
    cell: CardCell,
    readerLang: Lang,
    showError: Boolean,
    onCopy: (String) -> Unit,
    onDelete: () -> Unit,
    onRetry: () -> Unit,
    onSpeak: (CardTranslation) -> Unit,
    turn: Turn,
    modifier: Modifier = Modifier,
    retryEnabled: Boolean = true,
    onEdit: ((String) -> Unit)? = null,
    shape: Shape = CardShape,
) {
    val motion = MaterialTheme.motionScheme
    val listening = card.stage == CardStage.Listening || card.stage == CardStage.Recognizing
    val text = when (cell) {
        is CardCell.Hearing -> cell.text
        is CardCell.Source -> cell.text
        is CardCell.Translation -> cell.translation.text
        is CardCell.Whole -> {
            ResultCard(
                card = card, onCopy = onCopy, onDelete = onDelete, onRetry = onRetry,
                onSpeak = onSpeak, modifier = modifier,
                retryEnabled = retryEnabled, onEdit = onEdit, shape = shape, turn = turn,
                translations = listOf(cell.translation),
                errorLangs = errorLangs(card, readerLang),
            )
            return
        }
    }
    val waiting = text.isEmpty() && when (cell) {
        is CardCell.Hearing -> listening
        is CardCell.Source -> false
        is CardCell.Translation -> card.stage == CardStage.Translating
        is CardCell.Whole -> false
    }
    // An error before anything was heard leaves this side blank; the other side carries the message.
    if (text.isEmpty() && !waiting && !showError) return

    val readerRes = rememberLangResources(readerLang)
    TappableCard(
        card,
        source = card.source,
        translations = card.translations,
        onCopy = onCopy, onDelete = onDelete, onSpeak = onSpeak,
        modifier = modifier, turn = turn, onEdit = onEdit, editEnabled = retryEnabled, shape = shape,
    ) {
        Column(
            Modifier
                .animateContentSize(motion.defaultSpatialSpec())
                .padding(start = 18.dp, end = 14.dp, top = 8.dp, bottom = 8.dp),
        ) {
            if (waiting) {
                SkeletonLines(Modifier.fillMaxWidth())
            } else if (text.isNotEmpty()) {
                when (cell) {
                    is CardCell.Translation -> TranslationBlock(
                        translation = cell.translation,
                        streaming = true,
                        speechEnabled = card.stage == CardStage.Done,
                        onSpeak = { onSpeak(cell.translation) },
                        prefix = readerRes.getString(R.string.face_speaker_other),
                    )
                    is CardCell.Source -> {
                        val colors = MaterialTheme.colorScheme
                        val body = rememberStreamingAnnotatedString(text, colors.onSurfaceVariant)
                        val annotated = prefixedText(
                            prefix = readerRes.getString(R.string.face_speaker_self),
                            body = body,
                            prefixStyle = SpanStyle(color = colors.primary, fontWeight = FontWeight.Medium),
                        )
                        Text(
                            text = annotated,
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.onSurfaceVariant,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    else -> StreamingText(
                        text = text,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            if (showError) ErrorRow(card, errorLangs(card, readerLang), onRetry, retryEnabled, belowText = text.isNotEmpty() || waiting)
        }
    }
}

/**
 * A card that opens in a dialog once it has settled, on a tap or a long press, showing [source] and
 * [translations] with copy and delete, and a correction of the recognized text when [onEdit] is given.
 * A card still being heard or translated can't be opened yet, and has nothing final to copy.
 */
@Composable
private fun TappableCard(
    card: CardState,
    source: String,
    translations: List<CardTranslation>,
    onCopy: (String) -> Unit,
    onDelete: () -> Unit,
    onSpeak: (CardTranslation) -> Unit,
    modifier: Modifier = Modifier,
    turn: Turn = Turn.None,
    onEdit: ((String) -> Unit)? = null,
    editEnabled: Boolean = true,
    shape: Shape = CardShape,
    content: @Composable () -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    val settled = card.stage == CardStage.Done || card.stage == CardStage.Error
    val haptics = LocalHapticFeedback.current
    // Not tappable yet isn't disabled: it looks the same.
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .combinedClickable(
                enabled = settled,
                onClick = { open = true },
                onLongClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    open = true
                },
            ),
        shape = shape,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        content()
    }
    if (open) {
        val edit = onEdit?.takeIf { card.source.isNotEmpty() }
        CardDialog(
            card, source, translations.filter { it.text.isNotEmpty() },
            onCopy = { open = false; onCopy(it) },
            onDelete = { open = false; onDelete() },
            onSpeak = onSpeak,
            onEdit = edit?.let { { text: String -> open = false; it(text) } },
            editEnabled = editEnabled,
            onDismiss = { open = false },
            turn = turn,
        )
    }
}

/** A card opened up: its direction, its text in full, and what can be done with it. */
@Composable
private fun CardDialog(
    card: CardState,
    source: String,
    translations: List<CardTranslation>,
    onCopy: (String) -> Unit,
    onDelete: () -> Unit,
    onSpeak: (CardTranslation) -> Unit,
    onEdit: ((String) -> Unit)?,
    editEnabled: Boolean,
    onDismiss: () -> Unit,
    turn: Turn,
) {
    val colors = MaterialTheme.colorScheme
    val configuration = LocalConfiguration.current
    var editing by rememberSaveable { mutableStateOf(false) }
    var confirmDelete by rememberSaveable { mutableStateOf(false) }
    val bilingual = rememberBilingual(card.langs)
    // Face to face, the editor turns back upright: the keyboard follows the device, not either reader.
    val turn = if (editing) Turn.None else turn
    Dialog(
        onDismissRequest = onDismiss,
        // Turned, the platform width cap would become the dialog's height.
        properties = DialogProperties(usePlatformDefaultWidth = turn == Turn.None),
    ) {
        TurnedDialogWindow(turn)
        Surface(
            modifier = if (turn == Turn.None) {
                Modifier.heightIn(max = configuration.screenHeightDp.dp * 0.7f)
            } else {
                // About as wide as the portrait dialog. After turning, content height follows screen width.
                Modifier
                    .padding(vertical = 24.dp)
                    .turned(turn)
                    .widthIn(max = 360.dp)
                    .heightIn(max = configuration.screenWidthDp.dp * 0.7f)
            },
            shape = MaterialTheme.shapes.extraLarge,
            color = colors.surfaceContainerHigh,
        ) {
            Column(Modifier.padding(top = 24.dp, bottom = 16.dp)) {
                val header = if (editing) bilingual { it.getString(R.string.edit_source_title) } else listOf(card.direction())
                Column(Modifier.padding(horizontal = 24.dp)) {
                    for (line in header) {
                        Text(
                            line,
                            style = MaterialTheme.typography.labelLarge,
                            color = colors.primary,
                        )
                    }
                }
                Spacer(Modifier.size(16.dp))

                if (editing && onEdit != null) {
                    SourceEditor(
                        card.source,
                        enabled = editEnabled,
                        submitLabels = bilingual { it.getString(R.string.action_retranslate) },
                        cancelLabels = bilingual { it.getString(R.string.action_cancel) },
                        onSubmit = onEdit,
                        onCancel = { editing = false },
                    )
                } else {
                    // A long translation scrolls; the buttons stay in place.
                    val scroll = rememberScrollState()
                    Box(Modifier.weight(1f, fill = false)) {
                        Column(
                            Modifier
                                .then(if (turn == Turn.None) Modifier else Modifier.turnedScroll(scroll))
                                .verticalScroll(scroll, enabled = turn == Turn.None)
                                .padding(horizontal = 24.dp),
                        ) {
                            if (source.isNotEmpty()) Transcripts(source, card)
                            Translations(
                                translations, streaming = false, spaced = source.isNotEmpty(), speechEnabled = true,
                                onSpeak = onSpeak,
                            )
                            if (card.stage == CardStage.Error) {
                                if (source.isNotEmpty() || translations.isNotEmpty()) Spacer(Modifier.size(16.dp))
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(painterResource(R.drawable.ic_error), null, Modifier.size(20.dp), tint = colors.error)
                                    Spacer(Modifier.width(8.dp))
                                    Column {
                                        bilingual { it.getString(card.error.message()) }.forEach { message ->
                                            Text(
                                                message,
                                                style = MaterialTheme.typography.bodyMedium,
                                                color = colors.error,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        PersistentScrollbar(
                            scroll,
                            Modifier.align(Alignment.CenterEnd).fillMaxHeight().padding(end = 8.dp, top = 2.dp, bottom = 2.dp),
                        )
                    }

                    Spacer(Modifier.size(24.dp))
                    // Translations first: they're what the other person needs.
                    val plain = source.isEmpty() || translations.isEmpty()
                    val actions = buildList {
                        for (t in translations) {
                            val labels = bilingual { res ->
                                when {
                                    translations.size > 1 -> res.getString(R.string.action_copy_translation_to, t.to.nativeName())
                                    plain -> res.getString(R.string.action_copy)
                                    else -> res.getString(R.string.action_copy_translation)
                                }
                            }
                            add(Action(R.drawable.ic_copy, labels) { onCopy(t.text) })
                        }
                        if (source.isNotEmpty()) {
                            val labels = bilingual { res ->
                                res.getString(if (plain) R.string.action_copy else R.string.action_copy_original)
                            }
                            add(Action(R.drawable.ic_copy, labels) { onCopy(source) })
                        }
                        if (onEdit != null) {
                            add(
                                Action(
                                    R.drawable.ic_edit,
                                    bilingual { it.getString(R.string.action_edit_source) },
                                    enabled = editEnabled,
                                ) { editing = true },
                            )
                        }
                    }
                    Column(Modifier.padding(horizontal = 16.dp)) {
                        ActionGroup(actions)
                        if (actions.isNotEmpty()) Spacer(Modifier.size(12.dp))
                        ActionBar(
                            Action(
                                R.drawable.ic_delete,
                                bilingual { it.getString(R.string.action_delete) },
                                onClick = { confirmDelete = true },
                            ),
                            shape = BarShapes.single,
                            container = colors.errorContainer,
                            content = colors.onErrorContainer,
                            badge = colors.error,
                            onBadge = colors.onError,
                        )
                    }
                }
            }
        }
    }
    if (confirmDelete) {
        BilingualConfirmDialog(
            langs = card.langs,
            title = R.string.delete_card_title,
            body = R.string.delete_card_body,
            confirmLabel = R.string.action_delete,
            turn = turn,
            onConfirm = {
                confirmDelete = false
                onDelete()
            },
            onDismiss = { confirmDelete = false },
        )
    }
}

@Composable
internal fun BilingualConfirmDialog(
    langs: LangPair,
    @StringRes title: Int,
    @StringRes body: Int,
    @StringRes confirmLabel: Int,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    turn: Turn = Turn.None,
) {
    val bilingual = rememberBilingual(langs)
    val titles = bilingual { it.getString(title) }
    val bodies = bilingual { it.getString(body) }
    val cancelText = bilingual { it.getString(R.string.action_cancel) }.joinToString(" / ")
    val confirmText = bilingual { it.getString(confirmLabel) }.joinToString(" / ")

    BasicAlertDialog(
        onDismissRequest = onDismiss,
        modifier = if (turn == Turn.None) Modifier else Modifier.padding(vertical = 24.dp).turned(turn),
        properties = DialogProperties(usePlatformDefaultWidth = turn == Turn.None),
    ) {
        TurnedDialogWindow(turn)
        Surface(
            shape = MaterialTheme.shapes.extraLarge,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
        ) {
            Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Column {
                    for (line in titles) {
                        Text(line, style = MaterialTheme.typography.titleLarge)
                    }
                }
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    for (line in bodies) {
                        Text(
                            line,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Row(Modifier.align(Alignment.End), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = onDismiss) { Text(cancelText) }
                    TextButton(onClick = onConfirm) {
                        Text(confirmText, color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        }
    }
}

/** A slim scrollbar that remains visible whenever the transcript section overflows. */
@Composable
private fun PersistentScrollbar(scroll: ScrollState, modifier: Modifier = Modifier) {
    if (scroll.viewportSize <= 0 || scroll.maxValue <= 0) return
    val density = LocalDensity.current
    val colors = MaterialTheme.colorScheme
    BoxWithConstraints(
        modifier.width(3.dp).clip(CircleShape).background(colors.onSurface.copy(alpha = 0.08f)),
    ) {
        val trackPx = with(density) { maxHeight.toPx() }
        val viewportPx = scroll.viewportSize.toFloat()
        val contentPx = viewportPx + scroll.maxValue
        val minThumbPx = with(density) { 24.dp.toPx() }
        val thumbPx = (trackPx * viewportPx / contentPx).coerceIn(minThumbPx, trackPx)
        val offsetPx = (trackPx - thumbPx) * scroll.value / scroll.maxValue
        Box(
            Modifier
                .offset(y = with(density) { offsetPx.toDp() })
                .fillMaxWidth()
                .height(with(density) { thumbPx.toDp() })
                .clip(CircleShape)
                .background(colors.onSurfaceVariant.copy(alpha = 0.55f)),
        )
    }
}

/**
 * The card's translations under its speech. With more than one, each is named by its language, in that
 * language, so each reader finds theirs. [streaming] text grows as it arrives; the dialog shows it settled.
 */
@Composable
private fun Translations(
    translations: List<CardTranslation>,
    streaming: Boolean,
    spaced: Boolean = true,
    speechEnabled: Boolean,
    onSpeak: (CardTranslation) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val named = translations.size > 1
    translations.filter { it.text.isNotEmpty() }.forEachIndexed { i, t ->
        // Keyed by language: when one translation starts before the other, each keeps its own fade state
        // instead of inheriting the one that was in its position.
        key(t.to) {
            if (spaced || i > 0) Spacer(Modifier.size(if (named) 6.dp else 2.dp))
            if (named) {
                Text(t.to.nativeName(), style = MaterialTheme.typography.labelMedium, color = colors.primary)
                Spacer(Modifier.size(2.dp))
            }
            TranslationBlock(
                translation = t,
                streaming = streaming,
                speechEnabled = speechEnabled,
                onSpeak = { onSpeak(t) },
            )
        }
    }
}

private val SpeechButtonSize = 32.dp
private val SpeechGap = 6.dp
private val SpeechReserve = SpeechButtonSize + SpeechGap

/**
 * Translation text with an optional playback button anchored at the top-right of the first line.
 * Only line 1 leaves horizontal room for the button; wrapped lines below expand to full width.
 */
@Composable
private fun TranslationBlock(
    translation: CardTranslation,
    streaming: Boolean,
    speechEnabled: Boolean,
    onSpeak: () -> Unit,
    prefix: String? = null,
) {
    AnimatedContent(
        targetState = translation,
        contentKey = { it.revision },
        transitionSpec = { fadeIn(tween(150)) togetherWith fadeOut(tween(120)) },
        label = "translation correction",
    ) { displayed ->
        TranslationBlockContent(displayed, streaming, speechEnabled, onSpeak, prefix)
    }
}

@Composable
private fun TranslationBlockContent(
    translation: CardTranslation,
    streaming: Boolean,
    speechEnabled: Boolean,
    onSpeak: () -> Unit,
    prefix: String? = null,
) {
    val colors = MaterialTheme.colorScheme
    val style = MaterialTheme.typography.headlineSmallEmphasized
    val prefixStyle = SpanStyle(
        color = colors.primary,
        fontSize = MaterialTheme.typography.bodyMedium.fontSize,
        fontWeight = FontWeight.Medium,
    )
    val displayText = translation.text.trimEnd('\n', '\r')
    val bodyAnnotated = if (streaming) {
        rememberStreamingAnnotatedString(displayText, colors.onSurface)
    } else {
        AnnotatedString(displayText)
    }
    val annotated = prefixedText(prefix, bodyAnnotated, prefixStyle)
    val measureText = remember(displayText, prefix, prefixStyle) {
        prefixedText(prefix, AnnotatedString(displayText), prefixStyle)
    }

    Column(Modifier.fillMaxWidth()) {
        if (!speechEnabled) {
            Text(annotated, Modifier.fillMaxWidth(), color = colors.onSurface, style = style)
        } else {
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val textMeasurer = rememberTextMeasurer()
                val density = LocalDensity.current
                val reservePx = with(density) { SpeechReserve.roundToPx() }
                val line1WidthPx = (constraints.maxWidth - reservePx).coerceAtLeast(1)
                val layout = remember(measureText, style, line1WidthPx) {
                    textMeasurer.measure(
                        text = measureText,
                        style = style,
                        constraints = Constraints(maxWidth = (line1WidthPx - 1).coerceAtLeast(1)),
                    )
                }
                val rawSplit = if (layout.lineCount > 1) layout.getLineEnd(0, visibleEnd = false) else annotated.length
                if (rawSplit <= 0 || rawSplit >= annotated.length) {
                    Box(Modifier.fillMaxWidth()) {
                        Text(
                            text = annotated,
                            style = style,
                            color = colors.onSurface,
                            modifier = Modifier.fillMaxWidth().padding(end = SpeechReserve),
                        )
                        SpeechButton(translation, onSpeak, Modifier.align(Alignment.TopEnd))
                    }
                } else {
                    val line1End = if (annotated[rawSplit - 1] == '\n') rawSplit - 1 else rawSplit
                    Column(Modifier.fillMaxWidth()) {
                        Box(Modifier.fillMaxWidth()) {
                            Text(
                                text = annotated.subSequence(0, line1End),
                                style = style,
                                color = colors.onSurface,
                                modifier = Modifier.fillMaxWidth().padding(end = SpeechReserve),
                            )
                            SpeechButton(translation, onSpeak, Modifier.align(Alignment.TopEnd))
                        }
                        Text(
                            text = annotated.subSequence(rawSplit, annotated.length),
                            style = style,
                            color = colors.onSurface,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
            val playback = translation.playback
            if (playback is PlaybackState.Failed && playback.noVoice) {
                Spacer(Modifier.size(2.dp))
                Text(
                    stringResource(R.string.tts_unsupported_language),
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.error,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun SpeechButton(
    translation: CardTranslation,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val playback = translation.playback
    val playing = playback == PlaybackState.Playing
    val failed = playback is PlaybackState.Failed
    val description = stringResource(if (playing) R.string.tts_stop else R.string.tts_play)
    Box(
        modifier = modifier
            .size(SpeechButtonSize)
            .clip(CircleShape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        if (playback == PlaybackState.Preparing) {
            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
        } else {
            Icon(
                painterResource(if (playing) R.drawable.ic_stop else R.drawable.ic_volume_up),
                description,
                Modifier.size(20.dp),
                tint = if (failed) colors.error else colors.primary,
            )
        }
    }
}

private fun prefixedText(
    prefix: String?,
    body: AnnotatedString,
    prefixStyle: SpanStyle,
): AnnotatedString = if (prefix.isNullOrEmpty()) {
    body
} else {
    buildAnnotatedString {
        withStyle(prefixStyle) { append(prefix) }
        append(body)
    }
}

/**
 * The recognized [source], and under it, each on its own line and looking the same, what the card's other
 * recognition services heard. With several, each line has an info mark that names the service that heard it.
 */
@Composable
private fun Transcripts(source: String, card: CardState) {
    val service = card.sourceService
    if (card.alternatives.isEmpty() || service == null) {
        Text(source, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        return
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        TranscriptLine(source, service)
        for (alternative in card.alternatives) TranscriptLine(alternative.text, alternative.service)
    }
}

@Composable
private fun TranscriptLine(text: String, service: AsrService) {
    val colors = MaterialTheme.colorScheme
    val motion = MaterialTheme.motionScheme
    var named by remember { mutableStateOf(false) }
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text,
                style = MaterialTheme.typography.bodyLarge,
                color = colors.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            IconButton(onClick = { named = !named }, modifier = Modifier.size(32.dp)) {
                Icon(
                    painterResource(R.drawable.ic_info),
                    stringResource(R.string.asr_which_service),
                    Modifier.size(18.dp),
                    tint = if (named) colors.primary else colors.onSurfaceVariant,
                )
            }
        }
        AnimatedVisibility(
            visible = named,
            enter = expandVertically(motion.defaultSpatialSpec()) + fadeIn(motion.defaultEffectsSpec()),
            exit = shrinkVertically(motion.defaultSpatialSpec()) + fadeOut(motion.fastEffectsSpec()),
        ) {
            Text(service.label(), style = MaterialTheme.typography.labelMedium, color = colors.primary)
        }
    }
}

/** Typing what to say instead of saying it; the text is translated like recognized speech. */
@Composable
fun ManualInputDialog(langs: LangPair, onSubmit: (String) -> Unit, onDismiss: () -> Unit) {
    val bilingual = rememberBilingual(langs)
    Dialog(onDismissRequest = onDismiss) {
        Surface(shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
            Column(Modifier.padding(top = 24.dp, bottom = 16.dp)) {
                Column(Modifier.padding(horizontal = 24.dp)) {
                    for (line in bilingual { it.getString(R.string.manual_input) }) {
                        Text(
                            line,
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
                Spacer(Modifier.size(16.dp))
                SourceEditor(
                    "",
                    enabled = true,
                    submitLabels = bilingual { it.getString(R.string.action_translate) },
                    cancelLabels = bilingual { it.getString(R.string.action_cancel) },
                    onSubmit = onSubmit,
                    onCancel = onDismiss,
                    placeholders = bilingual { it.getString(R.string.manual_input_hint) },
                )
            }
        }
    }
}

/** The recognized text, open for correction before it is translated again; or, from empty, typed text. */
@Composable
private fun SourceEditor(
    source: String,
    enabled: Boolean,
    submitLabels: List<String>,
    cancelLabels: List<String>,
    onSubmit: (String) -> Unit,
    onCancel: () -> Unit,
    placeholders: List<String> = emptyList(),
) {
    val colors = MaterialTheme.colorScheme
    var text by rememberSaveable { mutableStateOf(source) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    OutlinedTextField(
        value = text,
        onValueChange = { text = it },
        placeholder = placeholders.takeIf { it.isNotEmpty() }?.let { lines ->
            {
                Column {
                    for (line in lines) Text(line)
                }
            }
        },
        textStyle = MaterialTheme.typography.bodyLarge,
        minLines = 3,
        maxLines = 8,
        shape = MaterialTheme.shapes.large,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .focusRequester(focus),
    )
    Spacer(Modifier.size(20.dp))
    Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(BarGap)) {
        ActionBar(
            Action(
                R.drawable.ic_translate, submitLabels,
                // Unchanged text would only translate the same thing again.
                enabled = enabled && text.isNotBlank() && text.trim() != source,
            ) { onSubmit(text) },
            shape = BarShapes.first,
            container = colors.primaryContainer,
            content = colors.onPrimaryContainer,
            badge = colors.primary,
            onBadge = colors.onPrimary,
        )
        ActionBar(
            Action(R.drawable.ic_arrow_back, cancelLabels, onClick = onCancel),
            shape = BarShapes.last,
        )
    }
}

private class Action(
    @DrawableRes val icon: Int,
    val labels: List<String>,
    val enabled: Boolean = true,
    val onClick: () -> Unit,
)

private val BarGap = 3.dp

/** Bars stacked into one group: round at the group's outer ends, tight where two bars meet. */
private object BarShapes {
    private val outer = 20.dp
    private val inner = 6.dp
    val single = RoundedCornerShape(outer)
    val first = RoundedCornerShape(topStart = outer, topEnd = outer, bottomStart = inner, bottomEnd = inner)
    val middle = RoundedCornerShape(inner)
    val last = RoundedCornerShape(topStart = inner, topEnd = inner, bottomStart = outer, bottomEnd = outer)

    fun at(index: Int, count: Int) = when {
        count == 1 -> single
        index == 0 -> first
        index == count - 1 -> last
        else -> middle
    }
}

@Composable
private fun ActionGroup(actions: List<Action>) {
    if (actions.isEmpty()) return
    val colors = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(BarGap)) {
        actions.forEachIndexed { i, action ->
            // The first action leads; the rest stay quiet.
            ActionBar(
                action,
                shape = BarShapes.at(i, actions.size),
                badge = if (i == 0) colors.primary else colors.secondaryContainer,
                onBadge = if (i == 0) colors.onPrimary else colors.onSecondaryContainer,
            )
        }
    }
}

/** A full-width action: an icon in a round badge, then its label. */
@Composable
private fun ActionBar(
    action: Action,
    shape: RoundedCornerShape,
    container: Color = MaterialTheme.colorScheme.surfaceContainerHighest,
    content: Color = MaterialTheme.colorScheme.onSurface,
    badge: Color = MaterialTheme.colorScheme.secondaryContainer,
    onBadge: Color = MaterialTheme.colorScheme.onSecondaryContainer,
) {
    Surface(
        onClick = action.onClick,
        enabled = action.enabled,
        shape = shape,
        color = container,
        contentColor = content,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 60.dp)
            .alpha(if (action.enabled) 1f else 0.38f),
    ) {
        Row(
            Modifier.padding(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier.size(36.dp).clip(CircleShape).background(badge),
                contentAlignment = Alignment.Center,
            ) {
                Icon(painterResource(action.icon), null, Modifier.size(20.dp), tint = onBadge)
            }
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                for (line in action.labels) {
                    Text(
                        line,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

/** A card's corners: rounded, but not so much that short cards turn into pills at a small gap. */
private val CardShape = RoundedCornerShape(20.dp)

/** Which way the card translates, each language named in itself so both readers find theirs. */
private fun CardState.direction(): String {
    // Until the speech has been recognized, either direction is possible.
    if (translations.isEmpty()) return "${langs.first.nativeName()} ⇄ ${langs.second.nativeName()}"
    val to = translations.joinToString(" · ") { it.to.nativeName() }
    return sourceLang?.let { "${it.nativeName()} → $to" } ?: "→ $to"
}

/** What went wrong, with a retry when there is recognized text to resend. */
@Composable
private fun ErrorRow(
    card: CardState,
    langs: List<Lang>,
    onRetry: () -> Unit,
    retryEnabled: Boolean,
    belowText: Boolean,
) {
    if (card.stage != CardStage.Error) return
    // Alone in the card, it takes the card's own padding.
    if (belowText) Spacer(Modifier.size(6.dp))
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(
            painterResource(R.drawable.ic_error), null,
            Modifier.size(20.dp), tint = MaterialTheme.colorScheme.error,
        )
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f)) {
            langs.map { rememberLangResources(it).getString(card.error.message()) }.distinct().forEach { message ->
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
        // Without recognized text there is nothing to resend.
        if (card.canRetry) {
            val retryLabels = langs.map { rememberLangResources(it).getString(R.string.action_retry) }.distinct()
            TextButton(onClick = onRetry, enabled = retryEnabled) { Text(retryLabels.joinToString(" / ")) }
        }
    }
}

internal fun errorLangs(card: CardState, readerLang: Lang?): List<Lang> =
    readerLang?.let(::listOf) ?: listOf(card.langs.first, card.langs.second).distinct()

private fun ErrorKind?.message(): Int = when (this) {
    ErrorKind.Microphone -> R.string.error_mic
    ErrorKind.NoSpeech -> R.string.error_no_speech
    ErrorKind.Timeout -> R.string.error_timeout
    ErrorKind.Configuration -> R.string.error_configuration
    ErrorKind.Authentication -> R.string.error_authentication
    ErrorKind.Permission -> R.string.error_permission
    ErrorKind.RateLimit -> R.string.error_rate_limit
    ErrorKind.Network -> R.string.error_network
    ErrorKind.Service -> R.string.error_service
    ErrorKind.Unknown, null -> R.string.error_generic
}
