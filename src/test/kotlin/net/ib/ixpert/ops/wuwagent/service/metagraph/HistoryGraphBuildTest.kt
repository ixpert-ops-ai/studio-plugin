package net.ib.ixpert.ops.wuwagent.service.metagraph

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.projectRoots.JavaSdk
import com.intellij.openapi.projectRoots.Sdk
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.openapi.ui.TestDialog
import com.intellij.openapi.ui.TestDialogManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess
import com.intellij.testFramework.IndexingTestUtil
import com.intellij.testFramework.JavaProjectTestCase
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.PsiTestUtil
import net.ib.ixpert.ops.wuwagent.service.metagraph.model.FrameworkType
import net.ib.ixpert.ops.wuwagent.service.metagraph.model.ProjectGraph
import net.ib.ixpert.ops.wuwagent.setting.SettingsState
import java.io.File
import java.util.concurrent.Callable

/**
 * 저장소 밖에 풀어 둔 소스로 운영 [ProjectGraphBuilder]를 IDE 화면 없이 돌려 전체 그래프(클래스와 리소스)를 만든다.
 * 운영 코드는 바꾸지 않는다. 결과는 빌더가 `<대상 폴더>/.meta/project-graph.json`에 저장한다.
 *
 * 프로퍼티가 없으면 돌지 않는다(기준 실행의 결과를 바꾸지 않는다).
 *  -Dhist.root0=<대상 폴더> … -Dhist.root3=<대상 폴더>  시험 하나가 폴더 하나를 맡는다(프로젝트를 섞지 않으려고 나눴다)
 *  -Dhist.base=<허용 폴더>   대상 폴더는 이 안에 있어야 한다. 빌더가 .meta와 .gitignore를 쓰므로 원본 프로젝트에 돌리지 않게 막는다
 *  -Dhist.libs=<jar 경로 목록 파일>  -Dhist.jdk=<JDK 17 폴더>
 *
 * 마지막 프레임워크 확인 창(ProjectGraphBuilder의 showChooseDialog)은 시험 환경에서 [TestDialogManager]가 대답한다.
 * -1(취소)로 답하면 빌더가 자동 감지 결과를 그대로 쓴다.
 */
class HistoryGraphBuildTest : JavaProjectTestCase() {

    private fun rootProp(): String? = System.getProperty("hist.root" + getTestName(true).removePrefix("root"))?.takeIf { it.isNotBlank() }

    override fun shouldRunTest(): Boolean = rootProp() != null && super.shouldRunTest()

    override fun getTestProjectJdk(): Sdk {
        val home = System.getProperty("hist.jdk") ?: System.getProperty("java.home")
        VfsRootAccess.allowRootAccess(testRootDisposable, home)
        return JavaSdk.getInstance().createJdk("17", home, false)
    }

    fun testRoot0() = build()
    fun testRoot1() = build()
    fun testRoot2() = build()
    fun testRoot3() = build()

    private fun build() {
        val base = File(requireNotNull(System.getProperty("hist.base")) { "-Dhist.base가 필요하다" }).canonicalFile
        val dir = File(rootProp()!!).canonicalFile
        check(dir.toPath().startsWith(base.toPath()) && dir != base) { "대상 폴더가 허용 폴더 밖이다: $dir" }
        val libs = System.getProperty("hist.libs")?.let { File(it).readLines(Charsets.UTF_8) }.orEmpty().filter { it.isNotBlank() }
        VfsRootAccess.allowRootAccess(testRootDisposable, dir.path, *libs.toTypedArray())

        val root: VirtualFile = requireNotNull(LocalFileSystem.getInstance().refreshAndFindFileByIoFile(dir)) { "폴더가 없다: $dir" }
        VfsUtil.markDirtyAndRefresh(false, true, true, root)
        PsiTestUtil.addContentRoot(module, root)
        root.findFileByRelativePath("src/main/java")?.let { PsiTestUtil.addSourceRoot(module, it) }
        if (libs.isNotEmpty())
            ModuleRootModificationUtil.addModuleLibrary(module, "deps", libs.map { VfsUtil.getUrlForLibraryRoot(File(it)) }, emptyList())
        IndexingTestUtil.waitUntilIndexesAreReady(project)

        val settings = SettingsState.getInstance().state
        val oldFramework = settings.frameworkType
        var asked: String? = null
        val oldDialog = TestDialogManager.setTestDialog(TestDialog { message -> asked = message; -1 })
        try {
            settings.frameworkType = FrameworkType.SPRING_MVC_MYBATIS // 빌더는 Anyframe인지만 본다
            val future = ApplicationManager.getApplication().executeOnPooledThread(Callable<ProjectGraph> {
                ProjectGraphBuilder(project, root).buildGraph()
            })
            val graph = PlatformTestUtil.waitForFuture(future, 300_000L)
            assertNotNull("프레임워크 확인 창을 거쳤다", asked)
            assertTrue("클래스와 리소스가 모두 있다", graph.files.isNotEmpty() && graph.resourceNodes.isNotEmpty())
            assertTrue("그래프 파일이 저장됐다", File(dir, ".meta/project-graph.json").isFile)
            println("[HISTORY-GRAPH] $dir type=${graph.graphType} framework=${graph.frameworkType} files=${graph.files.size} resources=${graph.resourceNodes.size} relationships=${graph.relationships.size}")
        } finally {
            TestDialogManager.setTestDialog(oldDialog)
            settings.frameworkType = oldFramework
        }
    }
}
