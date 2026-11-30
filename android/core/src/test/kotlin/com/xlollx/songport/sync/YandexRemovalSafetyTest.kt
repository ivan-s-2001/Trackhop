package com.xlollx.songport.sync

import com.xlollx.songport.model.Track
import org.junit.Assert.*
import org.junit.Test

class YandexRemovalSafetyTest {
    private fun t(id: String) = Track(id, id)
    @Test fun missingNewTrackBlocksDeletion() {
        assertFalse(YandexRemovalSafety.targetVerified(listOf(t("old")), listOf(t("new")), listOf(t("old"))))
    }
    @Test fun concurrentChangesBlockDeletion() {
        assertFalse(YandexRemovalSafety.targetVerified(listOf(t("old")), listOf(t("new")), listOf(t("old"), t("new"), t("external"))))
        assertFalse(YandexRemovalSafety.targetVerified(listOf(t("old")), listOf(t("new")), listOf(t("new"))))
    }
    @Test fun verifiedMembershipAllowsDeletion() {
        assertTrue(YandexRemovalSafety.targetVerified(listOf(t("old")), listOf(t("new")), listOf(t("new"), t("old"))))
    }
    @Test fun existingDuplicateMustRemain() {
        assertFalse(YandexRemovalSafety.targetVerified(listOf(t("old"), t("old")), emptyList(), listOf(t("old"))))
        assertTrue(YandexRemovalSafety.targetVerified(listOf(t("old")), listOf(t("old")), listOf(t("old"))))
    }
}
