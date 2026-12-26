package io.github.bryanheby.meowz.android.subscription

import java.io.IOException

enum class SubscriptionStage(val hint: String) {
    Address("Enter a valid HTTP or HTTPS subscription URL."),
    Download("Could not download the subscription."),
    Timeout("The subscription download timed out."),
    Size("The subscription exceeds the 5 MiB limit."),
    Validation("The downloaded configuration failed validation."),
}

/** Transport exceptions and nested causes can contain credentials. Only the stage may cross this boundary. */
class SubscriptionFailure(val stage: SubscriptionStage) : IOException(stage.hint)
