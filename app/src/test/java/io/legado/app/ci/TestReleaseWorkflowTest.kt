package io.legado.app.ci

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class TestReleaseWorkflowTest {

    private val workflowText by lazy {
        val userDir = requireNotNull(System.getProperty("user.dir"))
        val workflowFile = generateSequence(File(userDir)) {
            it.parentFile
        }.map {
            File(it, ".github/workflows/TestRelease.yml")
        }.first { it.isFile }
        workflowFile.readText().replace("\r\n", "\n")
    }

    private val lanzouUploaderText by lazy {
        val userDir = requireNotNull(System.getProperty("user.dir"))
        val scriptFile = generateSequence(File(userDir)) {
            it.parentFile
        }.map {
            File(it, ".github/scripts/lzy_web.py")
        }.first { it.isFile }
        scriptFile.readText().replace("\r\n", "\n")
    }

    @Test
    fun `test release runs for every master push`() {
        assertTrue(workflowText.contains("push:"))
        assertTrue(workflowText.contains("- master"))
        assertTrue(workflowText.contains("workflow_dispatch:"))
        assertTrue(workflowText.contains("commit_sha:"))
        assertTrue(workflowText.contains("ref: ${'$'}{{ inputs.commit_sha || github.sha }}"))
        assertTrue(workflowText.contains("ref: ${'$'}{{ needs.prepare.outputs.commit }}"))
        assertTrue(workflowText.contains("if: ${'$'}{{ !github.event.deleted }}"))
        assertTrue(workflowText.contains("group: test-release"))
        assertTrue(workflowText.contains("cancel-in-progress: false"))
        assertTrue(workflowText.contains("queue: max"))
        assertFalse(workflowText.contains("pull_request:"))
        assertFalse(workflowText.contains("github.event.pull_request"))
        assertFalse(workflowText.contains("github.event.head_commit"))
    }

    @Test
    fun `test release only publishes beta and lanzou artifacts`() {
        val publish = workflowText.substringAfter("  publish:")
        val publishAction = publish.indexOf("uses: ncipollo/release-action@v1")
        val prepareApks = publish.indexOf("beta_assets.py prepare")
        val verifyApks = publish.indexOf("beta_assets.py finish")

        assertTrue(workflowText.contains("tag: beta"))
        assertTrue(workflowText.contains("prerelease: true"))
        assertTrue(publish.contains("removeArtifacts: false"))
        assertTrue(publish.contains("replacesArtifacts: false"))
        assertTrue(publish.contains("updateOnlyUnreleased: true"))
        assertTrue(publish.contains("omitNameDuringUpdate: true"))
        assertTrue(publish.contains("artifactContentType: application/vnd.android.package-archive"))
        assertTrue(publish.contains("steps.beta-apks.outputs.artifacts"))
        assertTrue(workflowText.contains("name: legado_app_${'$'}{{ env.VERSION }}"))
        assertTrue(workflowText.contains("versionCode: ${'$'}{{ steps.set-ver.outputs.versionCode }}"))
        assertTrue(workflowText.contains("git rev-list \"${'$'}{base_commit}..HEAD\" --count --no-merges"))
        assertTrue(workflowText.contains("git show -s --format=%ct \"${'$'}COMMIT_SHA\""))
        assertTrue(workflowText.contains("date -d \"@${'$'}commit_epoch\" +%y%m%d%H"))
        assertTrue(workflowText.contains("Refusing beta version-code downgrade"))
        assertTrue(workflowText.contains("jq -r '.assets[]?.name' <<<\"\$beta_json\""))
        assertTrue(workflowText.contains("if [[ -z \"\$current_beta_code\" ]]; then"))
        assertTrue(workflowText.contains("jq -r '.body // empty' <<<\"\$beta_json\""))
        assertTrue(publish.contains("VERSION_CODE: ${'$'}{{ needs.prepare.outputs.versionCode }}"))
        assertTrue(publish.contains("<!-- legado-version-code:%s -->"))
        assertTrue(publish.contains("${'$'}{renamed%.apk}_vc${'$'}{VERSION_CODE}.apk"))
        assertTrue(publish.contains("omitBodyDuringUpdate: true"))
        assertTrue(prepareApks >= 0 && prepareApks < publishAction)
        assertTrue(verifyApks > publishAction)
        assertFalse(workflowText.contains("name: legado_test_"))
        assertTrue(workflowText.contains("此版本为提交测试版"))
        assertTrue(workflowText.contains("extract-latest-update.sh"))
        assertFalse(workflowText.contains("Branch: %s"))
        assertTrue(workflowText.contains("_测试版_${'$'}{RELEASE_LABEL}"))
        assertTrue(workflowText.contains("lzy_web.py"))
        assertFalse(workflowText.contains("test_lzy_web.py"))
        assertFalse(workflowText.contains("Deploy apk to server"))
        assertFalse(workflowText.contains("Post to Telegram Channel"))
        assertFalse(workflowText.contains("Push To \"test\" Branch"))
    }

    @Test
    fun `lanzou upload is a serialized post-publish matrix`() {
        val prepare = workflowText.substringAfter("  prepare:").substringBefore("\n  build:")
        val publish = workflowText.substringAfter("  publish:").substringBefore("\n  lanzou:")
        val lanzou = workflowText.substringAfter("  lanzou:")
        val upload = lanzou.substringAfter("      - name: Upload To Lanzou")
        val beforeUpload = lanzou.substringBefore("      - name: Upload To Lanzou")

        assertTrue(workflowText.contains("- &verify-beta-version-code"))
        assertTrue(workflowText.contains("beta_json=\$(gh api"))
        assertFalse(workflowText.contains("2>/dev/null"))

        assertTrue(workflowText.contains("- *verify-beta-version-code"))
        assertTrue(publish.contains("- *verify-beta-version-code"))
        assertTrue(publish.indexOf("- *verify-beta-version-code") < publish.indexOf("- name: Update Beta Tag"))
        assertFalse(prepare.contains("secrets.LANZOU_ID"))
        assertFalse(prepare.contains("secrets.LANZOU_PSD"))
        assertFalse(publish.contains("secrets.LANZOU_ID"))
        assertFalse(publish.contains("secrets.LANZOU_PSD"))
        assertFalse(publish.contains("LANZOU_FOLDER_ID"))
        assertFalse(publish.contains("Prepare Lanzou APKs"))
        assertTrue(lanzou.contains("needs: [prepare, publish]"))
        assertTrue(lanzou.contains("fail-fast: false"))
        assertTrue(lanzou.contains("max-parallel: 1"))
        assertTrue(lanzou.contains("type: [release, releaseA]"))
        assertTrue(lanzou.contains("name: legado.test.${'$'}{{ matrix.type }}"))
        assertTrue(lanzou.contains("ref: ${'$'}{{ needs.prepare.outputs.commit }}"))
        assertTrue(lanzou.contains("! -name '*_universal*.apk'"))
        assertTrue(lanzou.contains("-name '*_universal*.apk' -delete"))
        assertTrue(lanzou.contains("Expected one arm APK"))
        assertTrue(lanzou.contains("_vc${'$'}{VERSION_CODE}_测试版_${'$'}{RELEASE_LABEL}.apk"))
        assertTrue(lanzou.contains("LANZOU_FOLDER_ID: 14420688"))
        assertTrue(upload.contains("ylogin: ${'$'}{{ secrets.LANZOU_ID }}"))
        assertTrue(upload.contains("phpdisk_info: ${'$'}{{ secrets.LANZOU_PSD }}"))
        assertTrue(upload.contains("timeout-minutes: 35"))
        assertFalse(beforeUpload.contains("secrets.LANZOU_ID"))
        assertFalse(beforeUpload.contains("secrets.LANZOU_PSD"))
        assertTrue(upload.contains("lzy_web.py"))
        assertFalse(publish.contains("lzy_web.py"))
    }

    @Test
    fun `lanzou uploader propagates login and upload failures`() {
        assertTrue(lanzouUploaderText.contains("with open(file_dir, \"rb\") as upload_stream:"))
        assertTrue(lanzouUploaderText.contains("return 0 if upload(argv[0], argv[1]) else 1"))
        assertTrue(lanzouUploaderText.contains("sys.exit(main(sys.argv[1:]))"))
        assertFalse(lanzouUploaderText.contains("\"name\": '{file_name}'"))
        assertFalse(lanzouUploaderText.contains("retry_tim+"))
        assertTrue(lanzouUploaderText.contains("mydisk.php?item=files&action=index&u="))
        assertTrue(lanzouUploaderText.contains("allow_redirects=False"))
        assertTrue(lanzouUploaderText.contains("accounts.woozooo.com"))
    }
}
