package dev.essencia.mobile.library

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import dev.essencia.mobile.components.EssenciaButton
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaModalSheet
import dev.essencia.mobile.components.EssenciaTextField
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes
import uniffi.essencia_core.CollectionFfi

/**
 * Collections management sheets split out of [LibraryScreen] (Wave 2,
 * 2026-12-23): the create/delete/rename sheets and the Markdown share
 * sheet. The sheet states stay owned by the screen (the BackHandler
 * and the floating New/Share buttons drive them); the masonry feed,
 * filter pills, and BackHandler stay in LibraryScreen.kt.
 */
@Composable
internal fun LibraryCollectionSheets(
    showCollectionSheetState: MutableState<Boolean>,
    collectionNameState: MutableState<String>,
    onCreateCollection: (String) -> Unit,
    pendingDeleteCollectionState: MutableState<CollectionFfi?>,
    onDeleteCollection: (CollectionFfi) -> Unit,
    collectionIdState: MutableState<String?>,
    pendingRenameCollectionState: MutableState<CollectionFfi?>,
    renameNameState: MutableState<String>,
    onRenameCollection: (CollectionFfi, String) -> Unit,
    shareCollectionState: MutableState<CollectionFfi?>,
    onShareCollectionMarkdown: (CollectionFfi) -> String?,
    menuCollectionState: MutableState<CollectionFfi?>,
) {
    var showCollectionSheet by showCollectionSheetState
    var collectionName by collectionNameState
    var pendingDeleteCollection by pendingDeleteCollectionState
    var collectionId by collectionIdState
    var pendingRenameCollection by pendingRenameCollectionState
    var renameName by renameNameState
    var shareCollection by shareCollectionState
    var menuCollection by menuCollectionState
    val colors = EssenciaTheme.colors

    // New collection (ADR-0079): CREATE-ONLY sheet (2026-12-14) —
    // name field + create. Rename/delete live on the collections
    // list rows as swipe actions, not in this sheet.
    if (showCollectionSheet) {
        EssenciaModalSheet(onDismiss = { showCollectionSheet = false }) {
            Text(
                "New collection",
                color = colors.textPrimary,
                fontSize = EssenciaTypeSizes.body,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            EssenciaTextField(
                value = collectionName,
                onValueChange = { collectionName = it },
                placeholder = "Collection name",
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
            EssenciaButton(
                label = "Create collection",
                variant = EssenciaButtonVariant.Primary,
                enabled = collectionName.isNotBlank(),
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    onCreateCollection(collectionName.trim())
                    collectionName = ""
                    showCollectionSheet = false
                },
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        }
    }

    pendingDeleteCollection?.let { collection ->
        EssenciaModalSheet(onDismiss = { pendingDeleteCollection = null }) {
            Text(
                "Delete collection?",
                color = colors.textPrimary,
                fontSize = EssenciaTypeSizes.body,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            Text(
                "\"${collection.name}\" will stop listing. Its captures stay " +
                    "in your library untouched.",
                color = colors.textSecondary,
                fontSize = EssenciaTypeSizes.small,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.md),
            ) {
                EssenciaButton(
                    modifier = Modifier.weight(1f),
                    label = "Cancel",
                    variant = EssenciaButtonVariant.Secondary,
                    onClick = { pendingDeleteCollection = null },
                )
                EssenciaButton(
                    modifier = Modifier.weight(1f),
                    label = "Delete collection",
                    variant = EssenciaButtonVariant.Destructive,
                    onClick = {
                        onDeleteCollection(collection)
                        if (collectionId == collection.id) collectionId = null
                        pendingDeleteCollection = null
                        showCollectionSheet = false
                    },
                )
            }
        }
    }

    // Rename (2026-12-14): seeded with the current name; Save is
    // enabled only for a non-blank, changed name. Core trims again
    // and rejects blank. The manage sheet stays open underneath so
    // the renamed row is visible once collections reload.
    pendingRenameCollection?.let { collection ->
        EssenciaModalSheet(onDismiss = { pendingRenameCollection = null }) {
            Text(
                "Rename collection",
                color = colors.textPrimary,
                fontSize = EssenciaTypeSizes.body,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            EssenciaTextField(
                value = renameName,
                onValueChange = { renameName = it },
                placeholder = "Collection name",
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.md),
            ) {
                EssenciaButton(
                    modifier = Modifier.weight(1f),
                    label = "Cancel",
                    variant = EssenciaButtonVariant.Secondary,
                    onClick = { pendingRenameCollection = null },
                )
                EssenciaButton(
                    modifier = Modifier.weight(1f),
                    label = "Save name",
                    variant = EssenciaButtonVariant.Primary,
                    enabled = renameName.isNotBlank() &&
                        renameName.trim() != collection.name,
                    onClick = {
                        onRenameCollection(collection, renameName.trim())
                        pendingRenameCollection = null
                    },
                )
            }
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        }
    }

    // Long-press menu (2026-12-23 handout): the discoverable twin of
    // the row swipes. Renaming and deleting open their existing
    // sheets; this menu closes first so two dialogs never stack.
    menuCollection?.let { collection ->
        EssenciaModalSheet(onDismiss = { menuCollection = null }) {
            Text(
                collection.name,
                color = colors.textPrimary,
                fontSize = EssenciaTypeSizes.body,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.md),
            ) {
                EssenciaButton(
                    modifier = Modifier.weight(1f),
                    label = "Rename",
                    variant = EssenciaButtonVariant.Secondary,
                    onClick = {
                        menuCollection = null
                        renameName = collection.name
                        pendingRenameCollection = collection
                    },
                )
                EssenciaButton(
                    modifier = Modifier.weight(1f),
                    label = "Delete",
                    variant = EssenciaButtonVariant.Destructive,
                    onClick = {
                        menuCollection = null
                        pendingDeleteCollection = collection
                    },
                )
            }
        }
    }

    // Collection Markdown share (2026-12-21): preview + share/save
    // for the picked collection; text only, never media blobs.
    shareCollection?.let { collection ->
        CollectionShareSheet(
            collection = collection,
            markdown = { onShareCollectionMarkdown(collection) },
            onDismiss = { shareCollection = null },
        )
    }
}