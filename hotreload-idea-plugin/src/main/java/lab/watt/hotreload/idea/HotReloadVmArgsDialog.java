package lab.watt.hotreload.idea;

import com.intellij.openapi.ide.CopyPasteManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.DialogWrapper;
import com.intellij.ui.components.JBLabel;
import com.intellij.ui.components.JBScrollPane;
import com.intellij.util.ui.JBUI;

import javax.swing.Action;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JPanel;
import javax.swing.JTextArea;
import java.awt.BorderLayout;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.datatransfer.StringSelection;

/**
 * 展示可复制的 HotReload VM 参数模板。
 */
final class HotReloadVmArgsDialog extends DialogWrapper {

    private final String template;
    private JTextArea textArea;

    private HotReloadVmArgsDialog(Project project, String template) {
        super(project, true);
        this.template = template;
        setTitle("导出 HotReload VM 参数");
        setOKButtonText("关闭");
        init();
    }

    static void show(Project project) {
        String template = HotReloadVmArgsTemplate.build(project);
        new HotReloadVmArgsDialog(project, template).show();
    }

    @Override
    protected JComponent createCenterPanel() {
        textArea = new JTextArea(template);
        textArea.setEditable(false);
        textArea.setLineWrap(false);
        textArea.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        textArea.setCaretPosition(0);

        JBScrollPane scrollPane = new JBScrollPane(textArea);
        scrollPane.setPreferredSize(new Dimension(780, 540));

        JBLabel hint = new JBLabel("模板中的 agent 与状态文件路径已按当前环境解析，可直接复制使用；请按实际场景替换 <...> 占位符。");
        hint.setBorder(JBUI.Borders.emptyBottom(6));

        JButton copyButton = new JButton("复制全部");
        copyButton.addActionListener(event -> {
            CopyPasteManager.getInstance().setContents(new StringSelection(template));
            copyButton.setText("已复制");
        });

        JPanel bottom = new JPanel(new BorderLayout());
        bottom.setBorder(JBUI.Borders.emptyTop(6));
        bottom.add(copyButton, BorderLayout.EAST);

        JPanel root = new JPanel(new BorderLayout());
        root.setBorder(JBUI.Borders.empty(4, 4));
        root.add(hint, BorderLayout.NORTH);
        root.add(scrollPane, BorderLayout.CENTER);
        root.add(bottom, BorderLayout.SOUTH);
        return root;
    }

    @Override
    protected Action[] createActions() {
        return new Action[]{getOKAction()};
    }

    @Override
    public JComponent getPreferredFocusedComponent() {
        return textArea;
    }
}
