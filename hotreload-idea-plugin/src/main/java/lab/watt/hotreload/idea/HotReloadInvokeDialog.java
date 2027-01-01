package lab.watt.hotreload.idea;

import com.intellij.icons.AllIcons;
import com.intellij.openapi.ide.CopyPasteManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.DialogWrapper;
import com.intellij.openapi.util.text.StringUtil;
import com.intellij.ui.components.JBLabel;
import com.intellij.ui.components.JBList;
import com.intellij.ui.components.JBScrollPane;
import com.intellij.ui.components.JBTextField;
import com.intellij.util.ui.JBUI;
import com.intellij.util.ui.UIUtil;

import javax.swing.Action;
import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.ComboBoxModel;
import javax.swing.DefaultComboBoxModel;
import javax.swing.DefaultListModel;
import javax.swing.JButton;
import javax.swing.JComboBox;
import javax.swing.JComponent;
import javax.swing.JPanel;
import javax.swing.JTextArea;
import javax.swing.ListSelectionModel;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import javax.swing.event.ListSelectionEvent;
import javax.swing.event.ListSelectionListener;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.datatransfer.StringSelection;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 方法调用面板：选择类 / Spring Bean / 方法，填写 JSON 参数，调用 {@code POST /invoke} 展示结果。
 * 支持调用历史、错误展示、复制结果。
 */
public final class HotReloadInvokeDialog extends DialogWrapper {

    private static final Color COLOR_ERROR = new Color(0xCF222E);
    private static final Color COLOR_OK = new Color(0x1A7F37);

    private final Project project;
    private final JBTextField targetField = new JBTextField();
    private final JComboBox<String> methodCombo = new JComboBox<>();
    private final JBTextField methodNameField = new JBTextField();
    private final JBList<String> methodList = new JBList<>();
    private final JTextArea argsArea = new JTextArea();
    private final JTextArea resultArea = new JTextArea();
    private final JBLabel statusLabel = new JBLabel("");
    private final JBLabel historyHint = new JBLabel("");
    private final List<String> callHistory = new ArrayList<>();
    private final DefaultListModel<String> historyModel = new DefaultListModel<>();

    private int controlPort;
    private String controlToken;
    private boolean loadingMethods;
    private boolean methodSelected;

    private HotReloadInvokeDialog(Project project) {
        super(project, true);
        this.project = project;
        setTitle("HotReload 方法调用面板");
        setOKButtonText("调用");
        setCancelButtonText("关闭");
        init();
    }

    public static void show(Project project) {
        new HotReloadInvokeDialog(project).show();
    }

    @Override
    protected JComponent createCenterPanel() {
        controlPort = HotReloadControlClient.resolvePort(project);
        controlToken = HotReloadControlClient.resolveToken(project);

        JPanel root = new JPanel(new BorderLayout());
        root.setBorder(JBUI.Borders.empty(8, 10));

        // --- 目标选择 ---
        JBLabel targetLabel = new JBLabel("类全名 / Spring Bean 名：");
        targetLabel.setDisplayedMnemonic('T');
        targetField.getDocument().addDocumentListener(new DocumentListener() {
            @Override
            public void insertUpdate(DocumentEvent e) {
                refreshMethods();
            }

            @Override
            public void removeUpdate(DocumentEvent e) {
                refreshMethods();
            }

            @Override
            public void changedUpdate(DocumentEvent e) {
                refreshMethods();
            }
        });

        JPanel targetRow = new JPanel(new BorderLayout());
        targetRow.add(targetLabel, BorderLayout.NORTH);
        targetRow.add(targetField, BorderLayout.CENTER);

        // --- 方法选择 ---
        JBLabel methodLabel = new JBLabel("方法（输入或从列表选择）：");
        JPanel methodRow = new JPanel(new BorderLayout());
        methodRow.add(methodLabel, BorderLayout.NORTH);
        JPanel methodInputRow = new JPanel(new BorderLayout());
        methodInputRow.add(methodNameField, BorderLayout.CENTER);
        JButton refreshButton = new JButton("发现方法", AllIcons.Actions.Refresh);
        refreshButton.setFocusable(false);
        refreshButton.addActionListener(e -> refreshMethods());
        methodInputRow.add(refreshButton, BorderLayout.EAST);
        methodRow.add(methodInputRow, BorderLayout.CENTER);

        JBScrollPane methodListScroll = new JBScrollPane(methodList);
        methodListScroll.setPreferredSize(new Dimension(0, 120));
        methodList.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        methodList.addListSelectionListener(new ListSelectionListener() {
            @Override
            public void valueChanged(ListSelectionEvent e) {
                if (!e.getValueIsAdjusting() && methodList.getSelectedIndex() >= 0) {
                    String selected = methodList.getSelectedValue();
                    if (selected != null) {
                        methodNameField.setText(selected);
                    }
                }
            }
        });

        JPanel methodSection = new JPanel(new BorderLayout());
        methodSection.add(methodRow, BorderLayout.NORTH);
        methodSection.add(methodListScroll, BorderLayout.CENTER);

        JButton clearMethodsButton = new JButton("清空列表");
        clearMethodsButton.setFocusable(false);
        clearMethodsButton.addActionListener(e -> {
            methodList.setModel(new DefaultListModel<>());
            methodCombo.setModel(new DefaultComboBoxModel<>());
        });
        JPanel methodButtons = new JPanel(new BorderLayout());
        methodButtons.add(clearMethodsButton, BorderLayout.EAST);
        methodSection.add(methodButtons, BorderLayout.SOUTH);

        // --- 参数 ---
        JBLabel argsLabel = new JBLabel("JSON 参数（数组，如 [\"hello\", 42, true]）：");
        argsArea.setEditable(true);
        argsArea.setRows(3);
        argsArea.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        argsArea.setText("[]");
        JBScrollPane argsScroll = new JBScrollPane(argsArea);
        argsScroll.setPreferredSize(new Dimension(0, 70));

        // --- 结果 ---
        JBLabel resultLabel = new JBLabel("调用结果：");
        resultArea.setEditable(false);
        resultArea.setRows(6);
        resultArea.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        resultArea.setCaretPosition(0);
        JBScrollPane resultScroll = new JBScrollPane(resultArea);
        resultScroll.setPreferredSize(new Dimension(0, 120));

        JButton copyResultButton = new JButton("复制结果");
        copyResultButton.setFocusable(false);
        copyResultButton.addActionListener(e -> {
            String text = resultArea.getText();
            if (text != null && !text.isBlank()) {
                CopyPasteManager.getInstance().setContents(new StringSelection(text));
                copyResultButton.setText("已复制");
            }
        });
        JPanel resultButtons = new JPanel(new BorderLayout());
        resultButtons.add(copyResultButton, BorderLayout.EAST);
        JPanel resultSection = new JPanel(new BorderLayout());
        resultSection.add(resultLabel, BorderLayout.NORTH);
        resultSection.add(resultScroll, BorderLayout.CENTER);
        resultSection.add(resultButtons, BorderLayout.SOUTH);

        // --- 调用历史 ---
        JBLabel historyLabel = new JBLabel("调用历史：");
        JBList<String> historyList = new JBList<>(historyModel);
        historyList.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        historyList.setCellRenderer(new HistoryCellRenderer());
        historyList.addListSelectionListener(new ListSelectionListener() {
            @Override
            public void valueChanged(ListSelectionEvent e) {
                if (!e.getValueIsAdjusting() && historyList.getSelectedIndex() >= 0) {
                    String entry = historyList.getSelectedValue();
                    if (entry != null) {
                        restoreFromHistory(entry);
                    }
                }
            }
        });
        JBScrollPane historyScroll = new JBScrollPane(historyList);
        historyScroll.setPreferredSize(new Dimension(0, 80));
        JPanel historySection = new JPanel(new BorderLayout());
        historySection.add(historyLabel, BorderLayout.NORTH);
        historySection.add(historyScroll, BorderLayout.CENTER);
        JButton clearHistoryButton = new JButton("清空历史");
        clearHistoryButton.setFocusable(false);
        clearHistoryButton.addActionListener(e -> {
            historyModel.clear();
            callHistory.clear();
        });
        JPanel historyButtons = new JPanel(new BorderLayout());
        historyButtons.add(clearHistoryButton, BorderLayout.EAST);
        historySection.add(historyButtons, BorderLayout.SOUTH);

        // --- 组装 ---
        JPanel topPanel = new JPanel();
        topPanel.setLayout(new BoxLayout(topPanel, BoxLayout.Y_AXIS));
        topPanel.add(targetRow);
        topPanel.add(Box.createVerticalStrut(JBUI.scale(6)));
        topPanel.add(methodSection);
        topPanel.add(Box.createVerticalStrut(JBUI.scale(6)));
        topPanel.add(argsLabel);
        topPanel.add(Box.createVerticalStrut(JBUI.scale(2)));
        topPanel.add(argsScroll);

        JPanel centerPanel = new JPanel(new BorderLayout());
        centerPanel.add(topPanel, BorderLayout.NORTH);
        centerPanel.add(resultSection, BorderLayout.CENTER);
        centerPanel.add(historySection, BorderLayout.SOUTH);

        root.add(centerPanel, BorderLayout.CENTER);
        root.add(statusLabel, BorderLayout.SOUTH);

        statusLabel.setText("控制端口：" + controlPort);

        return root;
    }

    @Override
    protected Action[] createActions() {
        return new Action[]{getOKAction(), getCancelAction()};
    }

    @Override
    public JComponent getPreferredFocusedComponent() {
        return targetField;
    }

    private void refreshMethods() {
        if (loadingMethods) {
            return;
        }
        String target = targetField.getText().trim();
        if (target.isEmpty()) {
            methodList.setModel(new DefaultListModel<>());
            methodCombo.setModel(new DefaultComboBoxModel<>());
            return;
        }
        loadingMethods = true;
        statusLabel.setText("正在发现方法…");
        statusLabel.setForeground(UIUtil.getContextHelpForeground());
        try {
            String response = HotReloadControlClient.listMethods(controlPort, controlToken,
                    isBeanTarget(target) ? null : target, isBeanTarget(target) ? target : null);
            if (response == null) {
                statusLabel.setText("无法连接控制接口（端口 " + controlPort + "），请确认应用已启动且端口正确");
                statusLabel.setForeground(COLOR_ERROR);
                loadingMethods = false;
                return;
            }
            List<String> methodNames = parseMethodNames(response);
            DefaultListModel<String> model = new DefaultListModel<>();
            DefaultComboBoxModel<String> comboModel = new DefaultComboBoxModel<>();
            for (String name : methodNames) {
                model.addElement(name);
                comboModel.addElement(name);
            }
            methodList.setModel(model);
            methodCombo.setModel(comboModel);
            statusLabel.setText("发现 " + methodNames.size() + " 个方法");
            statusLabel.setForeground(COLOR_OK);
        } catch (Exception e) {
            statusLabel.setText("发现方法失败：" + e.getMessage());
            statusLabel.setForeground(COLOR_ERROR);
        } finally {
            loadingMethods = false;
        }
    }

    private static boolean isBeanTarget(String target) {
        return target.startsWith("@");
    }

    private static List<String> parseMethodNames(String json) {
        List<String> names = new ArrayList<>();
        if (json == null || json.isBlank()) {
            return names;
        }
        try {
            Map<String, Object> parsed = parseJsonObject(json);
            Object methodsObj = parsed.get("methods");
            if (methodsObj instanceof List<?> methods) {
                for (Object item : methods) {
                    if (item instanceof Map<?, ?> map) {
                        Object name = map.get("name");
                        if (name != null) {
                            String methodName = String.valueOf(name);
                            String paramTypes = "";
                            Object paramTypesObj = map.get("paramTypes");
                            if (paramTypesObj instanceof List<?> params) {
                                List<String> paramList = new ArrayList<>();
                                for (Object p : params) {
                                    paramList.add(String.valueOf(p));
                                }
                                paramTypes = paramList.isEmpty() ? "" : "(" + String.join(", ", paramList) + ")";
                            }
                            Object isStatic = map.get("static");
                            String prefix = Boolean.TRUE.equals(isStatic) ? "static " : "";
                            names.add(prefix + methodName + paramTypes);
                        }
                    }
                }
            }
        } catch (Exception ignored) {
            // 解析失败时返回空列表
        }
        return names;
    }

    private static Map<String, Object> parseJsonObject(String json) {
        Map<String, Object> result = new ArrayList<Object>().stream()
                .collect(java.util.stream.Collectors.toMap(
                        k -> String.valueOf(k), v -> v, (a, b) -> a, java.util.LinkedHashMap::new));
        // 简易 JSON 对象解析：提取 "methods" 数组
        result = new java.util.LinkedHashMap<>();
        int methodsIdx = json.indexOf("\"methods\"");
        if (methodsIdx < 0) {
            return result;
        }
        int arrayStart = json.indexOf('[', methodsIdx);
        if (arrayStart < 0) {
            return result;
        }
        int depth = 0;
        int arrayEnd = -1;
        for (int i = arrayStart; i < json.length(); i++) {
            char c = json.charAt(i);
            if (c == '[') {
                depth++;
            } else if (c == ']') {
                depth--;
                if (depth == 0) {
                    arrayEnd = i;
                    break;
                }
            }
        }
        if (arrayEnd < 0) {
            return result;
        }
        String arrayContent = json.substring(arrayStart + 1, arrayEnd);
        List<Object> methodsList = parseJsonArray(arrayContent);
        result.put("methods", methodsList);
        return result;
    }

    @SuppressWarnings("unchecked")
    private static List<Object> parseJsonArray(String content) {
        List<Object> items = new ArrayList<>();
        int i = 0;
        while (i < content.length()) {
            char c = content.charAt(i);
            if (c == '{') {
                int depth = 0;
                int start = i;
                for (; i < content.length(); i++) {
                    char ch = content.charAt(i);
                    if (ch == '{') {
                        depth++;
                    } else if (ch == '}') {
                        depth--;
                        if (depth == 0) {
                            i++;
                            break;
                        }
                    }
                }
                String objStr = content.substring(start, i);
                items.add(parseJsonObjectSimple(objStr));
            } else {
                i++;
            }
        }
        return items;
    }

    private static Map<String, Object> parseJsonObjectSimple(String json) {
        Map<String, Object> map = new java.util.LinkedHashMap<>();
        json = json.trim();
        if (!json.startsWith("{") || !json.endsWith("}")) {
            return map;
        }
        String inner = json.substring(1, json.length() - 1).trim();
        if (inner.isEmpty()) {
            return map;
        }
        int i = 0;
        while (i < inner.length()) {
            while (i < inner.length() && Character.isWhitespace(inner.charAt(i))) {
                i++;
            }
            if (i >= inner.length()) {
                break;
            }
            if (inner.charAt(i) != '"') {
                i++;
                continue;
            }
            int keyStart = i + 1;
            int keyEnd = inner.indexOf('"', keyStart);
            if (keyEnd < 0) {
                break;
            }
            String key = inner.substring(keyStart, keyEnd);
            i = keyEnd + 1;
            while (i < inner.length() && Character.isWhitespace(inner.charAt(i))) {
                i++;
            }
            if (i >= inner.length() || inner.charAt(i) != ':') {
                break;
            }
            i++;
            while (i < inner.length() && Character.isWhitespace(inner.charAt(i))) {
                i++;
            }
            if (i >= inner.length()) {
                break;
            }
            char valueChar = inner.charAt(i);
            if (valueChar == '"') {
                int valueStart = i + 1;
                int valueEnd = valueStart;
                StringBuilder sb = new StringBuilder();
                while (valueEnd < inner.length()) {
                    char ch = inner.charAt(valueEnd);
                    if (ch == '\\' && valueEnd + 1 < inner.length()) {
                        sb.append(inner.charAt(valueEnd + 1));
                        valueEnd += 2;
                        continue;
                    }
                    if (ch == '"') {
                        break;
                    }
                    sb.append(ch);
                    valueEnd++;
                }
                map.put(key, sb.toString());
                i = valueEnd + 1;
            } else if (valueChar == '[') {
                int depth = 0;
                int start = i;
                for (; i < inner.length(); i++) {
                    char ch = inner.charAt(i);
                    if (ch == '[') {
                        depth++;
                    } else if (ch == ']') {
                        depth--;
                        if (depth == 0) {
                            i++;
                            break;
                        }
                    }
                }
                String arrayStr = inner.substring(start, i);
                List<String> list = new ArrayList<>();
                int j = 0;
                while (j < arrayStr.length()) {
                    char ch = arrayStr.charAt(j);
                    if (ch == '"') {
                        int s = j + 1;
                        int e = s;
                        StringBuilder sb = new StringBuilder();
                        while (e < arrayStr.length()) {
                            char c2 = arrayStr.charAt(e);
                            if (c2 == '\\' && e + 1 < arrayStr.length()) {
                                sb.append(arrayStr.charAt(e + 1));
                                e += 2;
                                continue;
                            }
                            if (c2 == '"') {
                                break;
                            }
                            sb.append(c2);
                            e++;
                        }
                        list.add(sb.toString());
                        j = e + 1;
                    } else {
                        j++;
                    }
                }
                map.put(key, list);
            } else if (valueChar == 't' || valueChar == 'f') {
                if (inner.startsWith("true", i)) {
                    map.put(key, Boolean.TRUE);
                    i += 4;
                } else if (inner.startsWith("false", i)) {
                    map.put(key, Boolean.FALSE);
                    i += 5;
                } else {
                    i++;
                }
            } else if (valueChar == 'n') {
                if (inner.startsWith("null", i)) {
                    map.put(key, null);
                    i += 4;
                } else {
                    i++;
                }
            } else {
                int start = i;
                while (i < inner.length() && inner.charAt(i) != ',' && inner.charAt(i) != '}') {
                    i++;
                }
                String numStr = inner.substring(start, i).trim();
                map.put(key, numStr);
            }
            while (i < inner.length() && (inner.charAt(i) == ',' || Character.isWhitespace(inner.charAt(i)))) {
                i++;
            }
        }
        return map;
    }

    private void restoreFromHistory(String entry) {
        int sep = entry.indexOf(" → ");
        if (sep < 0) {
            return;
        }
        String callPart = entry.substring(0, sep);
        String resultPart = entry.substring(sep + 3);
        int argSep = callPart.indexOf(" args=");
        int methodSep = callPart.lastIndexOf(".");
        if (methodSep < 0) {
            return;
        }
        String target = callPart.substring(0, callPart.lastIndexOf(' ', methodSep - 1));
        if (target == null || target.isBlank()) {
            return;
        }
        int lastSpace = target.lastIndexOf(' ');
        if (lastSpace >= 0) {
            target = target.substring(0, lastSpace);
        }
        targetField.setText(target.trim());
        String methodAndArgs = callPart.substring(methodSep + 1);
        if (argSep >= 0) {
            methodNameField.setText(methodAndArgs.substring(0, argSep));
            String argsStr = methodAndArgs.substring(argSep + 6);
            if (argsStr.startsWith("[") && argsStr.endsWith("]")) {
                argsArea.setText(argsStr);
            }
        } else {
            methodNameField.setText(methodAndArgs);
        }
        resultArea.setText(resultPart);
    }

    @Override
    protected void doOKAction() {
        String target = targetField.getText().trim();
        String methodName = methodNameField.getText().trim();
        if (target.isEmpty() || methodName.isEmpty()) {
            statusLabel.setText("请填写目标类/Bean 名和方法名");
            statusLabel.setForeground(COLOR_ERROR);
            return;
        }
        String argsText = argsArea.getText().trim();
        List<String> args = parseArgsJson(argsText);
        String bean = isBeanTarget(target) ? target.substring(1).trim() : null;
        String className = isBeanTarget(target) ? null : target;

        statusLabel.setText("调用中…");
        statusLabel.setForeground(UIUtil.getContextHelpForeground());
        try {
            String response = HotReloadControlClient.invoke(controlPort, controlToken,
                    className, bean, methodName, args);
            if (response == null) {
                statusLabel.setText("调用失败：无法连接控制接口（端口 " + controlPort + "）");
                statusLabel.setForeground(COLOR_ERROR);
                resultArea.setText("错误：无法连接控制接口\n请确认应用已启动且控制端口 " + controlPort + " 可达");
                return;
            }
            resultArea.setText(response);
            boolean isError = response.contains("\"ok\":false") || response.contains("\"error\"");
            if (isError) {
                statusLabel.setText("调用失败（详见结果区）");
                statusLabel.setForeground(COLOR_ERROR);
            } else {
                statusLabel.setText("调用成功");
                statusLabel.setForeground(COLOR_OK);
            }
            callHistory.add(target + "." + methodName + " args=" + argsText + " → " + truncate(response, 200));
            historyModel.addElement(callHistory.get(callHistory.size() - 1));
        } catch (Exception e) {
            statusLabel.setText("调用异常：" + e.getMessage());
            statusLabel.setForeground(COLOR_ERROR);
            resultArea.setText("异常：" + e.getMessage());
        }
        // 不关闭对话框，允许连续调用
    }

    private static List<String> parseArgsJson(String text) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        String trimmed = text.trim();
        if ("[]".equals(trimmed)) {
            return List.of();
        }
        if (!trimmed.startsWith("[") || !trimmed.endsWith("]")) {
            return List.of();
        }
        String inner = trimmed.substring(1, trimmed.length() - 1).trim();
        if (inner.isEmpty()) {
            return List.of();
        }
        List<String> args = new ArrayList<>();
        int i = 0;
        while (i < inner.length()) {
            while (i < inner.length() && Character.isWhitespace(inner.charAt(i))) {
                i++;
            }
            if (i >= inner.length()) {
                break;
            }
            char c = inner.charAt(i);
            if (c == '"') {
                int start = i + 1;
                StringBuilder sb = new StringBuilder();
                i = start;
                while (i < inner.length()) {
                    char ch = inner.charAt(i);
                    if (ch == '\\' && i + 1 < inner.length()) {
                        sb.append(inner.charAt(i + 1));
                        i += 2;
                        continue;
                    }
                    if (ch == '"') {
                        break;
                    }
                    sb.append(ch);
                    i++;
                }
                args.add(sb.toString());
                i++;
            } else if (c == 'n' && inner.startsWith("null", i)) {
                args.add(null);
                i += 4;
            } else if (c == 't' && inner.startsWith("true", i)) {
                args.add("true");
                i += 4;
            } else if (c == 'f' && inner.startsWith("false", i)) {
                args.add("false");
                i += 5;
            } else {
                int start = i;
                while (i < inner.length() && inner.charAt(i) != ',') {
                    i++;
                }
                String val = inner.substring(start, i).trim();
                args.add(val);
                i++;
            }
            while (i < inner.length() && (inner.charAt(i) == ',' || Character.isWhitespace(inner.charAt(i)))) {
                i++;
            }
        }
        return args;
    }

    private static String truncate(String text, int max) {
        if (text == null) {
            return "";
        }
        return text.length() <= max ? text : text.substring(0, max) + "…";
    }

    private static final class HistoryCellRenderer extends javax.swing.DefaultListCellRenderer {
        @Override
        public Component getListCellRendererComponent(javax.swing.JList<?> list, Object value,
                                                     int index, boolean isSelected, boolean cellHasFocus) {
            JComponent component = (JComponent) super.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus);
            if (value != null && value.toString().length() > 80) {
                component.setToolTipText(value.toString());
            }
            return component;
        }
    }
}
