package com.buddylabs.pinglide.ui.components

import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import com.buddylabs.pinglide.R
import com.buddylabs.pinglide.domain.identity.AccountSession
import com.buddylabs.pinglide.domain.identity.LoginState
import com.buddylabs.pinglide.domain.identity.RestorationState

@Composable
internal fun AccountPresentationHost(
    session: AccountSession,
    login: LoginState,
    restoration: RestorationState,
    content: @Composable () -> Unit
) {
    val account by session.state.collectAsState()
    val context = LocalContext.current
    LaunchedEffect(session, context) {
        session.backgroundFailures.collect { failure ->
            if (session.state.value.failureGeneration == failure) {
                Toast.makeText(context, R.string.account_error, Toast.LENGTH_SHORT).show()
            }
        }
    }
    LaunchedEffect(login) {
        if (login in setOf(LoginState.Error, LoginState.Unavailable, LoginState.RestorationError)) {
            session.clearPresentation()
        }
    }
    LaunchedEffect(restoration) {
        if (restoration in setOf(RestorationState.Error, RestorationState.AccountMismatch)) {
            session.clearPresentation()
        }
    }
    CompositionLocalProvider(LocalAccountState provides account, content = content)
}
