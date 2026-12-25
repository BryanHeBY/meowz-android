package io.github.bryanheby.meowz.android

import android.app.Application
import android.content.Context
import io.github.bryanheby.meowz.android.contract.MeowzBackend
import kotlinx.coroutines.CoroutineScope

internal object BackendFactory {
    fun create(context: Context, scope: CoroutineScope): MeowzBackend {
        (context.applicationContext as? Application)?.let(Core::init)
        return StandardMeowzBackend(context, scope)
    }
}
