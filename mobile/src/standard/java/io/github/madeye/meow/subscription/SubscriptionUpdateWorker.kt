package io.github.madeye.meow.subscription

import android.content.Context
import androidx.annotation.Keep
import androidx.work.WorkerParameters

/** Lets WorkManager instantiate periodic jobs saved before the package rename. */
@Keep
class SubscriptionUpdateWorker(context: Context, params: WorkerParameters) :
    io.github.bryanheby.meowz.android.subscription.SubscriptionUpdateWorker(context, params)
