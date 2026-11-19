package fr.codafine.suisuinian

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.ui.ColoredTreeCellRenderer
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.content.ContentFactory
import com.intellij.ui.treeStructure.Tree
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.io.File
import javax.swing.JTree
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath

/**
 * Left side, like Project / Commit: every file that has comments, and its threads.
 * Click a file → it opens with the conversations next to the code.
 */
class FilesToolWindowFactory : ToolWindowFactory, DumbAware {
    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        toolWindow.contentManager.addContent(
            ContentFactory.getInstance().createContent(FilesPanel(project, toolWindow), "", false))
    }
}

private data class FileNode(val path: String, val threads: List<ReviewThread>)

class FilesPanel(private val project: Project, toolWindow: ToolWindow) : SimpleToolWindowPanel(true, true) {
    private val store = ReviewStore.get(project)
    private val root = DefaultMutableTreeNode()
    private val model = DefaultTreeModel(root)
    private val tree = Tree(model).apply {
        isRootVisible = false
        showsRootHandles = true
        cellRenderer = Renderer()
    }

    init {
        val am = ActionManager.getInstance()
        val toolbar = am.createActionToolbar("SuiSuiNianFiles", DefaultActionGroup(am.getAction("SuiSuiNian.Submit")), true)
        toolbar.targetComponent = this
        setToolbar(toolbar.component)
        setContent(JBScrollPane(tree))
        tree.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                val path = tree.getPathForLocation(e.x, e.y) ?: return
                when (val obj = (path.lastPathComponent as DefaultMutableTreeNode).userObject) {
                    is FileNode -> SideBySide.open(project, obj.path, obj.threads.minOf { it.startLine })
                    is ReviewThread -> handleCommonLink(project, "open", obj.id)
                }
            }
        })
        project.messageBus.connect(toolWindow.disposable).subscribe(ReviewStore.TOPIC, ReviewListener {
            ApplicationManager.getApplication().invokeLater { if (!project.isDisposed) rebuild() }
        })
        rebuild()
    }

    private fun rebuild() {
        val open = (0 until tree.rowCount).mapNotNull { tree.getPathForRow(it) }
            .filter { tree.isExpanded(it) }
            .mapNotNull { ((it.lastPathComponent as DefaultMutableTreeNode).userObject as? FileNode)?.path }.toSet()
        root.removeAllChildren()
        store.threads.filter { it.startLine > 0 }.groupBy { it.file }.toSortedMap().forEach { (path, ts) ->
            val node = DefaultMutableTreeNode(FileNode(path, ts))
            ts.sortedBy { it.startLine }.forEach { node.add(DefaultMutableTreeNode(it)) }
            root.add(node)
        }
        model.reload()
        for (i in 0 until root.childCount) {
            val n = root.getChildAt(i) as DefaultMutableTreeNode
            val fn = n.userObject as FileNode
            // Expand files you had open, and any file that has something waiting for you.
            if (fn.path in open || fn.threads.any { StatusStyle.urgency(it.status) <= 2 })
                tree.expandPath(TreePath(arrayOf(root, n)))
        }
    }

    private class Renderer : ColoredTreeCellRenderer() {
        override fun customizeCellRenderer(tree: JTree, value: Any?, selected: Boolean, expanded: Boolean,
                                           leaf: Boolean, row: Int, hasFocus: Boolean) {
            when (val obj = (value as? DefaultMutableTreeNode)?.userObject) {
                is FileNode -> {
                    icon = FileTypeManager.getInstance().getFileTypeByFileName(File(obj.path).name).icon ?: AllIcons.FileTypes.Any_type
                    append(File(obj.path).name)
                    val dir = File(obj.path).parent
                    if (dir != null) append("  $dir", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                    val open = obj.threads.count { it.status != Status.RESOLVED && it.status != Status.REFERENCE }
                    append("  $open", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
                    // How many wait for me, in the color of the most urgent one.
                    val mine = obj.threads.filter { it.status in setOf(Status.PROPOSED, Status.EXPLAINED, Status.CHANGED) }
                    if (mine.isNotEmpty()) append("  ● ${mine.size} for you", SimpleTextAttributes(SimpleTextAttributes.STYLE_BOLD,
                        StatusStyle.color(mine.minBy { StatusStyle.urgency(it.status) }.status)))
                }
                is ReviewThread -> {
                    val color = StatusStyle.color(obj.status)
                    icon = StatusStyle.dot(obj.status)
                    val lines = if (obj.startLine == obj.endLine) "L${obj.startLine}" else "L${obj.startLine}–${obj.endLine}"
                    val done = obj.status == Status.RESOLVED
                    append("$lines  ", SimpleTextAttributes(SimpleTextAttributes.STYLE_BOLD, color))
                    val first = obj.messages.firstOrNull()?.text?.lines()?.firstOrNull()?.take(60) ?: ""
                    append(first, if (done) SimpleTextAttributes.GRAYED_ATTRIBUTES else SimpleTextAttributes.REGULAR_ATTRIBUTES)
                    append("  ${StatusStyle.label(obj.status)} ${StatusStyle.flags(obj)}", SimpleTextAttributes(SimpleTextAttributes.STYLE_SMALLER, color))
                }
            }
        }
    }
}
