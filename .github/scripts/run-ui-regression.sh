#!/usr/bin/env bash
set -euo pipefail

trap 'adb pull /sdcard/Android/data/com.legado.app.debug/files/ui-regression app/build/ui-regression || true' EXIT

./gradlew :app:connectedAppDebugAndroidTest \
  --init-script .github/scripts/source-browser-test.init.gradle \
  -Pandroid.testInstrumentationRunnerArguments.class=io.legado.app.ui.code.CodeSelectionUiTest#bookOriginalReplacedWhileConfirming,io.legado.app.ui.code.CodeSelectionUiTest#rssOriginalReplacedWhileConfirming,io.legado.app.ui.book.read.PreloadVerificationUiTest,io.legado.app.ui.code.CodeSelectionUiTest#saveAfterTargetRulesChangeWithSameNameAndTime,io.legado.app.ui.code.CodeSelectionUiTest#overwriteCancelThenConfirm,io.legado.app.ui.code.CodeSelectionUiTest#saveAtUnoccupiedBookAddressKeepsFeedData,io.legado.app.ui.code.CodeSelectionUiTest#saveWithRejectedInsertPreservesBothSources,io.legado.app.ui.code.CodeSelectionUiTest#saveAfterTargetChangesDoesNotDestroyUnconfirmedSource,io.legado.app.ui.code.CodeSelectionUiTest#rssSaveAfterTargetRulesChangeWithSameNameAndTime,io.legado.app.ui.code.CodeSelectionUiTest#rssOverwriteCancelThenConfirm,io.legado.app.ui.code.CodeSelectionUiTest#rssSaveAtUnoccupiedBookAddressKeepsFeedData,io.legado.app.ui.code.CodeSelectionUiTest#rssSaveWithRejectedInsertPreservesBothSources,io.legado.app.ui.code.CodeSelectionUiTest#rssSaveAfterTargetChangesDoesNotDestroyUnconfirmedSource,io.legado.app.data.RssSourceEditStateTest,io.legado.app.data.BookSourceCheckStateTest \
  --build-cache --no-daemon --max-workers=2
