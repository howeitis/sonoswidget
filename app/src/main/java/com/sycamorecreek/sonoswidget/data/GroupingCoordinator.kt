package com.sycamorecreek.sonoswidget.data

import android.util.Log
import com.sycamorecreek.sonoswidget.widget.ConnectionMode
import com.sycamorecreek.sonoswidget.widget.PendingWidgetOperation
import com.sycamorecreek.sonoswidget.widget.WidgetOperationType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Coordinates explicit speaker-grouping drafts against fresh household topology,
 * running add/remove SOAP commands in parallel and guaranteeing that
 * [WidgetOperationType.APPLYING_GROUPING] is always retired on completion or error.
 */
internal class GroupingCoordinator(
    private val local: LocalSonosTransport,
    private val session: RepositorySessionState,
    private val statePublisher: WidgetStatePublisher,
    private val environment: RepositoryEnvironment,
    private val canExecute: (Boolean, String) -> Boolean,
    private val pollAndWait: suspend () -> Unit,
    private val pushErrorMessage: suspend (String) -> Unit,
    private val settleDelayMs: Long = DEFAULT_SETTLE_DELAY_MS
) {

    companion object {
        private const val TAG = "GroupingCoordinator"
        const val DEFAULT_SETTLE_DELAY_MS = 500L
        private const val FORCE_ZONE_REFRESH_WINDOW_MS = 8_000L
    }

    /** Applies an explicit grouping draft; no membership changes occur before this call. */
    suspend fun applyGroupingDraft(
        selectedSpeakerIds: Set<String>,
        expectedTargetId: String
    ): Boolean {
        val current = statePublisher.current
        if (!canExecute(current.capabilities.canGroup, "apply grouping")) return false
        if (session.activeConnectionMode == ConnectionMode.CLOUD) return false
        val targetGeneration = session.roomTargetGeneration
        if (!session.isGroupingTargetCurrent(expectedTargetId, targetGeneration)) {
            Log.d(TAG, "Ignoring grouping draft for an obsolete room target")
            return false
        }
        if (current.pendingOperations.any { it.type == WidgetOperationType.APPLYING_GROUPING }) {
            Log.d(TAG, "Ignoring duplicate grouping apply while one is in flight")
            return false
        }

        val ip = session.activeSpeakerIp ?: return false
        val port = session.activeSpeakerPort
        val groups = local.getZoneGroupState(ip, port) ?: return false
        if (!session.isGroupingTargetCurrent(expectedTargetId, targetGeneration) || ip != session.activeSpeakerIp) {
            Log.d(TAG, "Discarding grouping topology for an obsolete room target")
            return false
        }
        session.cachedZoneGroups = groups
        session.lastZoneRefreshMs = environment.nowMs()
        val activeId = session.activeZoneId ?: return false
        val activeGroup = groups.firstOrNull { group -> group.members.any { it.uuid == activeId } }
            ?: return false
        val coordinatorId = activeGroup.coordinatorId
        val desired = selectedSpeakerIds + coordinatorId
        val members = groups.flatMap { it.members }.distinctBy { it.uuid }
        val operationId = session.nextOperationId("group")
        statePublisher.addPendingOperation(
            PendingWidgetOperation(
                id = operationId,
                type = WidgetOperationType.APPLYING_GROUPING,
                targetId = coordinatorId,
                affectedField = "grouping",
                startedAtMs = environment.nowMs()
            )
        )

        return try {
            val actions = members.mapNotNull { member ->
                if (member.uuid == coordinatorId) return@mapNotNull null
                val groupedHere = activeGroup.members.any { it.uuid == member.uuid }
                when {
                    member.uuid in desired && !groupedHere -> member to true
                    member.uuid !in desired && groupedHere -> member to false
                    else -> null
                }
            }
            if (!session.isGroupingTargetCurrent(expectedTargetId, targetGeneration) || ip != session.activeSpeakerIp) {
                Log.d(TAG, "Stopping grouping apply after room target changed")
                return false
            }
            val results = coroutineScope {
                actions.map { (member, add) ->
                    async(Dispatchers.IO) {
                        if (!session.isGroupingTargetCurrent(expectedTargetId, targetGeneration) ||
                            ip != session.activeSpeakerIp
                        ) {
                            return@async false
                        }
                        if (add) local.addToGroup(member.ip, member.port, coordinatorId)
                        else local.removeFromGroup(member.ip, member.port)
                    }
                }.awaitAll()
            }
            val succeeded = results.all { it }

            if (settleDelayMs > 0L) delay(settleDelayMs)
            session.forceZoneRefreshUntilMs = environment.nowMs() + FORCE_ZONE_REFRESH_WINDOW_MS
            if (!session.isGroupingTargetCurrent(expectedTargetId, targetGeneration) || ip != session.activeSpeakerIp) {
                return false
            }
            session.cachedZoneGroups = local.getZoneGroupState(ip, port)
            session.lastZoneRefreshMs = environment.nowMs()
            pollAndWait()
            if (!succeeded) {
                pushErrorMessage("Some speakers could not be regrouped. Review the selection and try again.")
            }
            succeeded
        } finally {
            withContext(NonCancellable) {
                statePublisher.retirePendingOperation(operationId)
            }
        }
    }
}
