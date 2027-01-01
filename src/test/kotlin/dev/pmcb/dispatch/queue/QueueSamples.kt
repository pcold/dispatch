package dev.pmcb.dispatch.queue

import dev.pmcb.dispatch.Setting
import dev.pmcb.dispatch.Settings
import java.nio.file.Path

internal const val LINEAR_KEY = "lin_secret"

internal fun engineSettings(home: Path, vararg settings: Pair<Setting<*>, String>): Settings =
    Settings(
        mapOf<Setting<*>, String>(
            Setting.DISPATCH_HOME to "$home",
            Setting.LINEAR_TEAM to "ABC",
            Setting.LINEAR_API_KEY to LINEAR_KEY,
            Setting.GH_REPO to "example-owner/example-repo",
        ) + settings,
    )
