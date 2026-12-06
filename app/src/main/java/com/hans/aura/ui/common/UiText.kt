package com.hans.aura.ui.common

import android.content.res.Resources
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.hans.aura.R
import java.util.Locale

/**
 * A message picked outside composition. ViewModels keep this instead of a
 * finished sentence, and the screen resolves it in the current language.
 */
sealed interface UiText {
    /** Text Aura did not write, such as an exception or server message. */
    data class Raw(val value: String) : UiText

    /** A string resource whose arguments, if any, are all %s. */
    data class Res(@param:StringRes val id: Int, val args: List<String?> = emptyList()) : UiText
}

@Composable
fun UiText.resolve(): String = when (this) {
    is UiText.Raw -> value
    is UiText.Res -> stringResource(id, *args.map { it.toString() }.toTypedArray())
}

/** The failure's own message, or [fallback] when it has none. */
fun Throwable.toUiText(@StringRes fallback: Int = R.string.error_load): UiText =
    message?.let { UiText.Raw(it) } ?: UiText.Res(fallback)

/**
 * Language of the strings actually in use, which is not the system locale when
 * Aura has no translation for it and falls back to English.
 */
fun Resources.textLocale(): Locale = Locale.forLanguageTag(getString(R.string.language_tag))
