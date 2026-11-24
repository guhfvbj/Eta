package io.github.mangi.eta.ui.screens.prompts

import io.github.mangi.eta.agent.prompt.PromptCustomization
import io.github.mangi.eta.agent.prompt.SystemPromptDefault
import io.github.mangi.eta.agent.prompt.SystemPromptSegment

internal data class PromptEditDiff(
    val changedSegments: List<SegmentDelta>,
) {
    data class SegmentDelta(
        val segment: SystemPromptSegment,
        val beforeChars: Int,
        val afterChars: Int,
    )

    companion object {
        fun of(
            defaults: List<SystemPromptDefault>,
            before: PromptCustomization,
            after: PromptCustomization,
        ): PromptEditDiff = PromptEditDiff(defaults.mapNotNull { (segment, default) ->
            val previous = before.overrideFor(segment) ?: default
            val next = after.overrideFor(segment) ?: default
            if (previous == next) null else SegmentDelta(segment, previous.length, next.length)
        })
    }
}
