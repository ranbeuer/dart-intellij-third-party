// Copyright 2000-2024 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package com.jetbrains.lang.dart.ide.actions;

import com.intellij.codeInsight.hint.HintUtil;
import com.intellij.openapi.actionSystem.*;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.ModalityState;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.fileTypes.FileTypeRegistry;
import com.intellij.openapi.module.Module;
import com.intellij.openapi.module.ModuleUtilCore;
import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.project.DumbAware;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.roots.ProjectFileIndex;
import com.intellij.openapi.roots.ProjectRootManager;
import com.intellij.openapi.ui.popup.Balloon;
import com.intellij.openapi.ui.popup.JBPopupFactory;
import com.intellij.openapi.util.Disposer;
import com.intellij.openapi.util.NlsContexts;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.PsiDocumentManager;
import com.intellij.psi.PsiFile;
import com.intellij.psi.search.FileTypeIndex;
import com.intellij.psi.search.GlobalSearchScope;
import com.intellij.psi.search.GlobalSearchScopesCore;
import com.intellij.ui.JBColor;
import com.intellij.util.SmartList;
import com.intellij.util.ui.JBUI;
import com.intellij.util.ui.UIUtil;
import com.jetbrains.lang.dart.DartFileType;
import com.jetbrains.lang.dart.analytics.Analytics;
import com.jetbrains.lang.dart.analytics.AnalyticsData;
import com.jetbrains.lang.dart.analyzer.DartAnalysisServerService;
import com.jetbrains.lang.dart.sdk.DartSdk;
import com.jetbrains.lang.dart.sdk.DartSdkLibUtil;
import org.jetbrains.annotations.Nls;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import javax.swing.*;
import javax.swing.border.Border;
import javax.swing.border.CompoundBorder;
import javax.swing.border.LineBorder;
import java.awt.Color;
import java.util.List;

/**
 * An abstract {@link AnAction} for processing a single Dart file open in the editor,
 * or a group of selected Dart files.
 */
public abstract class AbstractDartFileProcessingAction extends AnAction implements DumbAware {

  private static final int HINT_TIMEOUT_MS = 4000;

  @Override
  public @NotNull ActionUpdateThread getActionUpdateThread() {
    return ActionUpdateThread.BGT;
  }

  @Override
  public void actionPerformed(final @NotNull AnActionEvent event) {
    final Project project = event.getProject();
    if (project == null) return;

    final DartSdk sdk = DartSdk.getDartSdk(project);
    if (sdk == null || !DartAnalysisServerService.isDartSdkVersionSufficient(sdk)) return;

    Analytics.report(AnalyticsData.forAction(this, event));

    PsiDocumentManager.getInstance(project).commitAllDocuments();
    final Editor editor = event.getData(CommonDataKeys.EDITOR);

    if (editor != null) {
      final PsiFile psiFile = PsiDocumentManager.getInstance(project).getPsiFile(editor.getDocument());
      if (psiFile == null || !isApplicableFile(project, psiFile.getVirtualFile())) return;
      runOverEditor(project, editor, psiFile);
    }
    else {
      final VirtualFile[] filesAndDirs = event.getData(CommonDataKeys.VIRTUAL_FILE_ARRAY);
      if (filesAndDirs != null && DartAnalysisServerService.getInstance(project).serverReadyForRequest()) {
        final List<VirtualFile> files = getApplicableVirtualFiles(project, filesAndDirs);
        runOverFiles(project, files);
      }
    }
  }

  protected abstract @NotNull @Nls String getActionTextForEditor();

  protected abstract @NotNull @Nls String getActionTextForFiles();

  protected abstract void runOverEditor(final @NotNull Project project,
                                        final @NotNull Editor editor,
                                        final @NotNull PsiFile psiFile);

  protected abstract void runOverFiles(final @NotNull Project project, final @NotNull List<VirtualFile> dartFiles);

  @Override
  public void update(final @NotNull AnActionEvent event) {
    final Presentation presentation = event.getPresentation();
    final Project project = event.getProject();
    if (project == null) {
      presentation.setEnabledAndVisible(false);
      return;
    }

    final DartSdk sdk = DartSdk.getDartSdk(project);
    if (sdk == null || !DartAnalysisServerService.isDartSdkVersionSufficient(sdk)) {
      presentation.setEnabledAndVisible(false);
      return;
    }

    final Editor editor = event.getData(CommonDataKeys.EDITOR);
    if (editor != null) {
      final PsiFile psiFile = PsiDocumentManager.getInstance(project).getPsiFile(editor.getDocument());
      // visible for any Dart file, but enabled for applicable only
      presentation.setVisible(psiFile != null && psiFile.getFileType() == DartFileType.INSTANCE);
      presentation.setEnabled(psiFile != null && isApplicableFile(project, psiFile.getVirtualFile()));
      presentation.setText(getActionTextForEditor());
      return;
    }

    final VirtualFile[] filesAndDirs = event.getData(CommonDataKeys.VIRTUAL_FILE_ARRAY);
    if (filesAndDirs == null) {
      presentation.setEnabledAndVisible(false);
      return;
    }

    presentation.setEnabledAndVisible(mayHaveApplicableDartFiles(project, filesAndDirs));
    presentation.setText(getActionTextForFiles());
  }

  public static void showHintLater(final @NotNull Editor editor, final @NotNull @NlsContexts.HintText String text, final boolean error) {
    // ModalityState.nonModal(): when the action ran under a modal progress dialog (e.g. Sort Members over LSP),
    // the hint is shown only after the dialog has closed.
    ApplicationManager.getApplication().invokeLater(() -> {
      if (editor.isDisposed() || !editor.getComponent().isShowing()) return;
      final JComponent label = error ? HintUtil.createErrorLabel(text) : HintUtil.createInformationLabel(text);
      final Color fillColor = label.getBackground();
      final Color borderColor = findLineBorderColor(label.getBorder());
      // The balloon paints the background, border and insets.
      label.setBorder(null);
      UIUtil.setNotOpaqueRecursively(label);
      // A balloon rather than an editor hint: the latter is shown as an IDE tooltip, which IdeTooltipManager hides as soon as
      // the mouse moves over any component with a tooltip (e.g. right after picking the action from the main menu).
      final Balloon balloon = JBPopupFactory.getInstance().createBalloonBuilder(label)
        .setFillColor(fillColor)
        .setBorderColor(borderColor)
        .setBorderInsets(JBUI.insets(8, 18))
        .setShowCallout(true)
        // Same shape as IDE tooltips (IdeTooltipManager): rounded corners, smoothly joined to the pointer.
        .setCornerRadius(JBUI.scale(8))
        .setPointerSize(JBUI.size(16, 8))
        .setHideOnKeyOutside(true)
        .setHideOnClickOutside(true)
        .setHideOnAction(true)
        .setAnimationCycle(0)
        .createBalloon();
      // The builder's fade-out time is not reliable for this kind of balloon, so hide it explicitly.
      final Timer timer = new Timer(HINT_TIMEOUT_MS, e -> balloon.hide());
      timer.setRepeats(false);
      Disposer.register(balloon, timer::stop);
      final Project project = editor.getProject();
      if (project != null) {
        // Closing the project hides the balloon and stops its timer.
        Disposer.register(project, balloon);
      }
      balloon.show(JBPopupFactory.getInstance().guessBestPopupLocation(editor), Balloon.Position.below);
      timer.start();
    }, ModalityState.nonModal(), o -> editor.isDisposed() || !editor.getComponent().isShowing());
  }

  /** Color of the (possibly nested in a {@link CompoundBorder}) {@link LineBorder} of a hint label. */
  private static @NotNull Color findLineBorderColor(final @Nullable Border border) {
    final Color color = findLineBorderColorOrNull(border);
    return color != null ? color : JBColor.border();
  }

  private static @Nullable Color findLineBorderColorOrNull(final @Nullable Border border) {
    if (border instanceof LineBorder line) return line.getLineColor();
    if (border instanceof CompoundBorder compound) {
      final Color outer = findLineBorderColorOrNull(compound.getOutsideBorder());
      return outer != null ? outer : findLineBorderColorOrNull(compound.getInsideBorder());
    }
    return null;
  }

  protected static @NotNull List<VirtualFile> getApplicableVirtualFiles(final @NotNull Project project,
                                                                        final VirtualFile @NotNull [] filesAndDirs) {
    final List<VirtualFile> result = new SmartList<>();

    GlobalSearchScope dirScope = null;

    for (VirtualFile fileOrDir : filesAndDirs) {
      ProgressManager.checkCanceled();
      if (fileOrDir.isDirectory()) {
        if (dirScope == null) {
          dirScope = GlobalSearchScopesCore.directoryScope(project, fileOrDir, true);
        }
        else {
          dirScope = dirScope.union(GlobalSearchScopesCore.directoryScope(project, fileOrDir, true));
        }
      }
      else if (isApplicableFile(project, fileOrDir)) {
        result.add(fileOrDir);
      }
    }

    if (dirScope != null) {
      for (VirtualFile file : FileTypeIndex
        .getFiles(DartFileType.INSTANCE, GlobalSearchScope.projectScope(project).intersectWith(dirScope))) {
        ProgressManager.checkCanceled();
        if (isApplicableFile(project, file)) {
          result.add(file);
        }
      }
    }

    return result;
  }

  protected static boolean isApplicableFile(final @NotNull Project project, final @Nullable VirtualFile file) {
    if (file == null || !FileTypeRegistry.getInstance().isFileOfType(file, DartFileType.INSTANCE)) return false;
    if (!ProjectFileIndex.getInstance(project).isInContent(file)) return false;

    final Module module = ModuleUtilCore.findModuleForFile(file, project);
    if (module == null) return false;
      return DartSdkLibUtil.isDartSdkEnabled(module);
  }

  private static boolean mayHaveApplicableDartFiles(final @NotNull Project project,
                                                    final VirtualFile @NotNull [] files) {
    for (VirtualFile fileOrDir : files) {
      if (!fileOrDir.isDirectory() && isApplicableFile(project, fileOrDir)) {
        return true;
      }

      if (fileOrDir.isDirectory() &&
          ProjectRootManager.getInstance(project).getFileIndex().isInContent(fileOrDir) &&
          FileTypeIndex.containsFileOfType(DartFileType.INSTANCE, GlobalSearchScopesCore.directoryScope(project, fileOrDir, true))) {
        return true;
      }
    }

    return false;
  }
}
