package io.legado.app.ui.association

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ImportBookSourceBlacklistTest {

    @Test
    fun `blacklisted new or updated sources are deselected by default`() {
        val newSource = ImportBookSourceStatus(isNew = true, isUpdate = false)
        val updateSource = ImportBookSourceStatus(isNew = false, isUpdate = true)

        assertFalse(
            resolveImportSourceSelection(
                status = newSource,
                manualSelection = null,
                selectExisting = false,
                isBlacklisted = true,
            )
        )
        assertFalse(
            resolveImportSourceSelection(
                status = updateSource,
                manualSelection = null,
                selectExisting = false,
                isBlacklisted = true,
            )
        )
    }

    @Test
    fun `manual re-selection and explicit reimport override blacklist default`() {
        val newSource = ImportBookSourceStatus(isNew = true, isUpdate = false)

        assertTrue(
            resolveImportSourceSelection(
                status = newSource,
                manualSelection = true,
                selectExisting = false,
                isBlacklisted = true,
            )
        )
        assertTrue(
            resolveImportSourceSelection(
                status = newSource,
                manualSelection = null,
                selectExisting = true,
                isBlacklisted = true,
            )
        )
    }

    @Test
    fun `bulk select avoids deadlock and vacuous truth when all items are blacklisted`() {
        val blacklistedFlags = listOf(true, true)
        val selectedFlags = mutableListOf(false, false)

        // 当全部都是黑名单且 includeBlacklisted = false 时，不可判定为已全选（防止空集真值）
        assertFalse(
            isAllBulkSelectableSelected(
                indices = blacklistedFlags.indices,
                isBulkSelectable = { idx ->
                    isBulkSelectableImportSource(
                        canImport = true,
                        isBlacklisted = blacklistedFlags[idx],
                        includeBlacklisted = false,
                    )
                },
                isSelected = { selectedFlags[it] },
            )
        )

        // 混合列表：选中所有非黑名单源后，isAllBulkSelectableSelected 返回 true，点击可取消全选
        val mixedBlacklist = listOf(false, true, false)
        val mixedSelected = mutableListOf(true, false, true)
        assertTrue(
            isAllBulkSelectableSelected(
                indices = mixedBlacklist.indices,
                isBulkSelectable = { idx ->
                    isBulkSelectableImportSource(
                        canImport = true,
                        isBlacklisted = mixedBlacklist[idx],
                        includeBlacklisted = false,
                    )
                },
                isSelected = { mixedSelected[it] },
            )
        )

        // 仅看黑名单筛选视图下（includeBlacklisted = true），可正常全选与取消全选
        assertFalse(
            isAllBulkSelectableSelected(
                indices = blacklistedFlags.indices,
                isBulkSelectable = { idx ->
                    isBulkSelectableImportSource(
                        canImport = true,
                        isBlacklisted = blacklistedFlags[idx],
                        includeBlacklisted = true,
                    )
                },
                isSelected = { selectedFlags[it] },
            )
        )
        selectedFlags[0] = true
        selectedFlags[1] = true
        assertTrue(
            isAllBulkSelectableSelected(
                indices = blacklistedFlags.indices,
                isBulkSelectable = { idx ->
                    isBulkSelectableImportSource(
                        canImport = true,
                        isBlacklisted = blacklistedFlags[idx],
                        includeBlacklisted = true,
                    )
                },
                isSelected = { selectedFlags[it] },
            )
        )
    }
}
