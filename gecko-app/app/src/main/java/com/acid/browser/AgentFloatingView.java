package com.acid.browser;

import com.ziro.veil.gecko.R;

import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * DSH-Style Floating Agent Conversation Window with live thinking blocks,
 * tool call cards, markdown responses, session management, and vertical drag repositioning.
 */
public class AgentFloatingView extends FrameLayout implements AcidOverlay {

    public static final int BTN_MODE_SEND = 0;
    public static final int BTN_MODE_STOP = 1;
    public static final int BTN_MODE_RESUME = 2;

    /**
     * Pure decision helper mapping (running, pausedForTakeover, hasInput) to the primary
     * action button state so typed follow-up instructions always display and act as "发送".
     */
    public static int resolveSendStopButtonMode(boolean running, boolean pausedForTakeover, boolean hasInput) {
        if (hasInput) {
            return BTN_MODE_SEND;
        }
        if (running) {
            return BTN_MODE_STOP;
        }
        if (pausedForTakeover) {
            return BTN_MODE_RESUME;
        }
        return BTN_MODE_SEND;
    }

    private static final String TAG = "AgentFloatingView";

    public interface AgentHostCallback {
        void onUnreadStateChanged(boolean hasUnread, boolean running, boolean pausedForTakeover);
        void onOpenModelSelector();
        void onOpenSessionsSheet();
        void onFloatingShown();
        void onPickAgentAttachments(int currentPendingCount);
        void onAgentInputFocusChanged(boolean focused);
    }

    public interface HeightProvider {
        int getAvailableHeight();
    }

    private final AcidAgentLoop mAgentLoop;
    private final AgentHostCallback mHostCallback;
    private HeightProvider mHeightProvider;

    private LinearLayout mDrawerPanel;
    private LinearLayout mAgentHeaderBar;
    private View mHeaderDivider;
    private View mInputDivider;
    private TextView mTvAgentSessionTitle;
    private TextView mTvAgentLoopStatus;
    private ScrollView mChatScrollView;
    private LinearLayout mChatStreamContainer;
    private View mEmptyWelcomeCard;
    private HorizontalScrollView mPendingAttachmentsScroll;
    private LinearLayout mPendingAttachmentsRow;
    private LinearLayout mAgentInputBar;
    private LinearLayout mBtnAttachFiles;
    private AcidIcons.SvgIconView mIconAttachFiles;
    private EditText mEtAgentTaskInput;
    private AcidIcons.BadgeButton mBtnAgentSendStop;
    private final List<AgentAttachmentHelper.AttachmentItem> mPendingAttachments =
        new ArrayList<AgentAttachmentHelper.AttachmentItem>();
    private final Map<String, Bitmap> mAttachmentThumbCache = new HashMap<String, Bitmap>();
    private AcidAsync.Handle mActiveImportHandle = null;
    private boolean mIsImportingAttachments = false;
    private int mPendingGeneration = 0;
    private AcidIcons.BadgeButton mBtnSessions;
    private AcidIcons.BadgeButton mBtnNewSession;
    private View mBtnModelConfig;
    private AcidIcons.SvgIconView mIconModelConfig;
    private AcidIcons.SvgIconView mIconCloseDrawer;
    private LinearLayout mContextUsagePill;
    private TextView mTvContextUsageText;
    private int mLastTotalTokens = 0;
    private int mLastPromptTokens = 0;
    private int mLastCachedTokens = 0;
    private int mLastLoopStep = 1;
    private final Map<String, ToolCardHolder> mToolCardHolders = new HashMap<String, ToolCardHolder>();
    private final Map<String, ThinkingViewHolder> mThinkingHolders = new HashMap<String, ThinkingViewHolder>();
    private final Map<String, AssistantViewHolder> mAssistantHolders = new HashMap<String, AssistantViewHolder>();

    private static final int INITIAL_RECENT_ITEMS_COUNT = 15;
    private static final int LOAD_MORE_BATCH_SIZE = 25;
    private int mRenderedStartIndex = 0;
    private AcidSessionStore.AgentSession mCurrentRenderedSession = null;
    private View mLoadEarlierHeaderCard = null;
    private TextView mTvLoadEarlierSummary = null;

    private float mUserTargetY = -1;
    private boolean mHasUnreadAgentMessage = false;
    private boolean mIsDarkMode = false;

    public AgentFloatingView(Context context, AcidAgentLoop agentLoop, AgentHostCallback hostCallback) {
        super(context);
        mAgentLoop = agentLoop;
        mHostCallback = hostCallback;
        setVisibility(View.GONE);

        // 1. Build Floating Inspector Panel
        mDrawerPanel = buildInspectorDrawer();
        FrameLayout.LayoutParams dLp = new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, AcidTheme.dp(context, 480), Gravity.TOP | Gravity.CENTER_HORIZONTAL
        );
        int padH = AcidTheme.dp(context, 10);
        dLp.leftMargin = padH;
        dLp.rightMargin = padH;
        addView(mDrawerPanel, dLp);

        applyTheme(false);
    }

    public void setHeightProvider(HeightProvider provider) {
        mHeightProvider = provider;
    }

    @Override
    public boolean handleBackPressed() {
        if (isShowing()) {
            dismiss();
            return true;
        }
        return false;
    }

    public boolean isShowing() {
        return getVisibility() == View.VISIBLE;
    }

    @Override
    public void show() {
        mHasUnreadAgentMessage = false;
        if (mHostCallback != null) {
            mHostCallback.onUnreadStateChanged(
                false,
                mAgentLoop != null && mAgentLoop.isRunning(),
                mAgentLoop != null && mAgentLoop.isPausedForTakeover()
            );
            mHostCallback.onFloatingShown();
        }
        setVisibility(View.VISIBLE);
        bringToFront();
        updateFloatingWindowPosition(false);
        post(new Runnable() {
            @Override
            public void run() {
                updateFloatingWindowPosition(false);
                scrollChatToBottom();
            }
        });
    }

    @Override
    public void dismiss() {
        if (mEtAgentTaskInput != null) {
            mEtAgentTaskInput.clearFocus();
        }
        if (mHostCallback != null) {
            mHostCallback.onAgentInputFocusChanged(false);
        }
        hideKeyboard();
        setVisibility(View.GONE);
    }

    public void toggle() {
        if (isShowing()) {
            dismiss();
        } else {
            show();
        }
    }

    public boolean hasUnread() {
        return mHasUnreadAgentMessage;
    }

    public void setHasUnread(boolean hasUnread) {
        mHasUnreadAgentMessage = hasUnread;
        if (mHostCallback != null) {
            mHostCallback.onUnreadStateChanged(
                mHasUnreadAgentMessage,
                mAgentLoop != null && mAgentLoop.isRunning(),
                mAgentLoop != null && mAgentLoop.isPausedForTakeover()
            );
        }
    }

    public void updateFloatingWindowPosition(boolean animated) {
        if (mDrawerPanel == null) return;
        int centerH = mHeightProvider != null ? mHeightProvider.getAvailableHeight() : getHeight();
        if (centerH <= 0) return;

        Context ctx = getContext();
        int topPadding = AcidTheme.dp(ctx, 8);
        int bottomPadding = AcidTheme.dp(ctx, 8);
        int minY = topPadding;
        int minCardH = AcidTheme.dp(ctx, 180);
        int defaultCardH = Math.min(AcidTheme.dp(ctx, 480), Math.max(minCardH, Math.round(centerH * 0.65f)));

        final float finalY;
        final int targetCardH;

        if (mUserTargetY < 0) {
            // Default: Resting comfortably at bottom
            targetCardH = defaultCardH;
            finalY = Math.max(minY, centerH - targetCardH - bottomPadding);
        } else {
            // User explicitly anchored card top:
            // Keep top anchored, and stretch bottom all the way to centerH - bottomPadding!
            // When IME pops up, centerH decreases; card height smoothly adapts with zero bottom gap.
            float maxAllowedY = Math.max(minY, centerH - minCardH - bottomPadding);
            finalY = Math.max(minY, Math.min(mUserTargetY, maxAllowedY));
            targetCardH = Math.max(minCardH, Math.round((centerH - bottomPadding) - finalY));
        }

        ViewGroup.LayoutParams lp = mDrawerPanel.getLayoutParams();
        if (lp != null && lp.height != targetCardH) {
            lp.height = targetCardH;
            mDrawerPanel.setLayoutParams(lp);
        }

        if (animated && Build.VERSION.SDK_INT >= 12) {
            mDrawerPanel.animate()
                .translationY(finalY)
                .setDuration(180)
                .start();
        } else {
            mDrawerPanel.setTranslationY(finalY);
        }
    }

    private LinearLayout buildInspectorDrawer() {
        final Context ctx = getContext();
        final LinearLayout panel = new LinearLayout(ctx);
        panel.setOrientation(LinearLayout.VERTICAL);
        int floatBg = AcidTheme.panelBg(mIsDarkMode);
        int floatBorder = AcidTheme.panelBorder(mIsDarkMode);
        panel.setBackground(AcidTheme.cardBorderBg(ctx, floatBg, floatBorder, 2, AcidTheme.RADIUS_SHEET));
        if (Build.VERSION.SDK_INT >= 21) {
            panel.setElevation(AcidTheme.dp(ctx, 16));
        }
        panel.setClickable(true);

        // 1. Header Bar
        LinearLayout headerRow = new LinearLayout(ctx);
        mAgentHeaderBar = headerRow;
        headerRow.setOrientation(LinearLayout.HORIZONTAL);
        headerRow.setGravity(Gravity.CENTER_VERTICAL);
        int padH = AcidTheme.dp(ctx, 12);
        int padV = AcidTheme.dp(ctx, 8);
        headerRow.setPadding(padH, padV, AcidTheme.dp(ctx, 8), padV);

        headerRow.setOnTouchListener(new OnTouchListener() {
            private float downRawY;
            private float startTransY;
            private boolean dragging;

            @Override
            public boolean onTouch(View v, MotionEvent event) {
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downRawY = event.getRawY();
                        startTransY = panel.getTranslationY();
                        dragging = false;
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        float dy = event.getRawY() - downRawY;
                        if (Math.abs(dy) > AcidTheme.dp(ctx, 6)) {
                            dragging = true;
                        }
                        if (dragging) {
                            int centerH = mHeightProvider != null ? mHeightProvider.getAvailableHeight() : getHeight();
                            int topP = AcidTheme.dp(ctx, 8);
                            int botP = AcidTheme.dp(ctx, 8);
                            int minH = AcidTheme.dp(ctx, 180);
                            float minY = topP;
                            float maxY = Math.max(minY, centerH - minH - botP);
                            float nextY = Math.min(maxY, Math.max(minY, startTransY + dy));
                            panel.setTranslationY(nextY);

                            int stretchH = Math.max(minH, Math.round((centerH - botP) - nextY));
                            ViewGroup.LayoutParams lp = panel.getLayoutParams();
                            if (lp != null && lp.height != stretchH) {
                                lp.height = stretchH;
                                panel.setLayoutParams(lp);
                            }
                        }
                        return true;
                    case MotionEvent.ACTION_UP:
                        if (!dragging) {
                            if (mHostCallback != null) {
                                mHostCallback.onOpenSessionsSheet();
                            }
                        } else {
                            mUserTargetY = panel.getTranslationY();
                            updateFloatingWindowPosition(false);
                        }
                        return true;
                }
                return false;
            }
        });

        AcidIcons.SvgIconView agentIcon = new AcidIcons.SvgIconView(ctx, AcidIcons.ICON_AGENT, AcidTheme.LIGHT_ACCENT, 18);
        headerRow.addView(agentIcon);

        LinearLayout titleCol = new LinearLayout(ctx);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams titleColLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        titleColLp.leftMargin = AcidTheme.dp(ctx, 8);
        titleColLp.rightMargin = AcidTheme.dp(ctx, 6);

        mTvAgentSessionTitle = new TextView(ctx);
        mTvAgentSessionTitle.setText(AcidLocale.tr("新对话"));
        mTvAgentSessionTitle.setTextColor(AcidTheme.LIGHT_TEXT);
        mTvAgentSessionTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_ITEM);
        mTvAgentSessionTitle.setTypeface(Typeface.DEFAULT_BOLD);
        mTvAgentSessionTitle.setSingleLine(true);
        mTvAgentSessionTitle.setEllipsize(TextUtils.TruncateAt.END);
        titleCol.addView(mTvAgentSessionTitle);

        mTvAgentLoopStatus = new TextView(ctx);
        mTvAgentLoopStatus.setText("DeepSeek / DeepSeek-V3 (Chat)");
        mTvAgentLoopStatus.setTextColor(AcidTheme.LIGHT_MUTED);
        mTvAgentLoopStatus.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_BADGE);
        mTvAgentLoopStatus.setSingleLine(true);
        mTvAgentLoopStatus.setEllipsize(TextUtils.TruncateAt.END);
        titleCol.addView(mTvAgentLoopStatus);

        headerRow.addView(titleCol, titleColLp);

        // Button: Sessions
        mBtnSessions = new AcidIcons.BadgeButton(
            ctx, AcidIcons.ICON_CHAT_LIST, "会话", AcidTheme.COLOR_BLUE, new OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (mHostCallback != null) {
                        mHostCallback.onOpenSessionsSheet();
                    }
                }
            }
        );
        headerRow.addView(mBtnSessions);

        // Button: New Session (+)
        mBtnNewSession = new AcidIcons.BadgeButton(
            ctx, AcidIcons.ICON_PLUS, "新对话", AcidTheme.LIGHT_ACCENT, new OnClickListener() {
                @Override
                public void onClick(View v) {
                    clearPendingAttachments(true);
                    if (mAgentLoop != null) {
                        mAgentLoop.startNewSession();
                    }
                }
            }
        );
        headerRow.addView(mBtnNewSession);

        // Button: Model Selector
        LinearLayout modelBtnBox = AcidIcons.createToolbarIconBtn(ctx, AcidIcons.ICON_MODEL, AcidTheme.LIGHT_MUTED, new OnClickListener() {
            @Override
            public void onClick(View v) {
                if (mHostCallback != null) {
                    mHostCallback.onOpenModelSelector();
                }
            }
        });
        mBtnModelConfig = modelBtnBox;
        mIconModelConfig = (AcidIcons.SvgIconView) modelBtnBox.getChildAt(0);
        headerRow.addView(mBtnModelConfig);

        // Context Usage & Cache Hit Rate Pill (Displayed when Agent is running/working)
        mContextUsagePill = new LinearLayout(ctx);
        mContextUsagePill.setOrientation(LinearLayout.HORIZONTAL);
        mContextUsagePill.setGravity(Gravity.CENTER_VERTICAL);
        int pillPadH = AcidTheme.dp(ctx, 8);
        int pillPadV = AcidTheme.dp(ctx, 4);
        mContextUsagePill.setPadding(pillPadH, pillPadV, pillPadH, pillPadV);
        mContextUsagePill.setBackground(AcidTheme.cardBorderBg(
            ctx, AcidTheme.softTint(AcidTheme.COLOR_BLUE, 32), AcidTheme.COLOR_BLUE, 1, AcidTheme.RADIUS_CONTROL
        ));
        LinearLayout.LayoutParams pillLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pillLp.rightMargin = AcidTheme.dp(ctx, 6);
        mContextUsagePill.setLayoutParams(pillLp);
        mContextUsagePill.setVisibility(View.GONE);

        mTvContextUsageText = new TextView(ctx);
        mTvContextUsageText.setText("0k/1M (0.0%) · 缓存 0%");
        mTvContextUsageText.setTextColor(AcidTheme.COLOR_BLUE);
        mTvContextUsageText.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_BADGE);
        mTvContextUsageText.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        mContextUsagePill.addView(mTvContextUsageText);

        mContextUsagePill.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                float pct = (mLastTotalTokens / 1000000.0f) * 100.0f;
                float hitRate = mLastPromptTokens > 0 ? ((mLastCachedTokens * 100.0f) / mLastPromptTokens) : 0f;
                AcidFeedback.info(
                    getContext(),
                    "上下文窗口: " + mLastTotalTokens + " / 1,000,000 (" + String.format(java.util.Locale.US, "%.2f%%", pct) + ")\n提示词缓存命中: " + String.format(java.util.Locale.US, "%.1f%%", hitRate) + " (" + mLastCachedTokens + " tokens)"
                );
            }
        });
        headerRow.addView(mContextUsagePill);

        // Button: Close
        LinearLayout btnCloseDrawer = AcidIcons.createToolbarIconBtn(ctx, AcidIcons.ICON_CLOSE, AcidTheme.LIGHT_MUTED, new OnClickListener() {
            @Override
            public void onClick(View v) {
                dismiss();
            }
        });
        mIconCloseDrawer = (AcidIcons.SvgIconView) btnCloseDrawer.getChildAt(0);
        headerRow.addView(btnCloseDrawer);

        panel.addView(headerRow, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        mHeaderDivider = new View(ctx);
        mHeaderDivider.setBackgroundColor(AcidTheme.LIGHT_BORDER);
        panel.addView(mHeaderDivider, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, AcidTheme.dp(ctx, 1)));

        // 2. Chat Stream ScrollView
        mChatScrollView = new ScrollView(ctx);
        mChatStreamContainer = new LinearLayout(ctx);
        mChatStreamContainer.setOrientation(LinearLayout.VERTICAL);
        int padC = AcidTheme.dp(ctx, 12);
        int padCv = AcidTheme.dp(ctx, 10);
        mChatStreamContainer.setPadding(padC, padCv, padC, padCv);
        mChatScrollView.addView(mChatStreamContainer, new ScrollView.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ));
        panel.addView(mChatScrollView, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        mInputDivider = new View(ctx);
        mInputDivider.setBackgroundColor(AcidTheme.LIGHT_BORDER);
        panel.addView(mInputDivider, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, AcidTheme.dp(ctx, 1)));

        // 2.5 Pending Attachments Preview Bar (max 5 files, hidden when empty)
        mPendingAttachmentsScroll = new HorizontalScrollView(ctx);
        mPendingAttachmentsScroll.setHorizontalScrollBarEnabled(false);
        mPendingAttachmentsScroll.setBackgroundColor(AcidTheme.LIGHT_SHEET_BG);
        mPendingAttachmentsScroll.setVisibility(View.GONE);
        mPendingAttachmentsRow = new LinearLayout(ctx);
        mPendingAttachmentsRow.setOrientation(LinearLayout.HORIZONTAL);
        mPendingAttachmentsRow.setGravity(Gravity.CENTER_VERTICAL);
        mPendingAttachmentsRow.setPadding(AcidTheme.dp(ctx, 10), AcidTheme.dp(ctx, 6), AcidTheme.dp(ctx, 10), AcidTheme.dp(ctx, 2));
        mPendingAttachmentsScroll.addView(mPendingAttachmentsRow, new HorizontalScrollView.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ));
        panel.addView(mPendingAttachmentsScroll, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ));

        // 3. Input Bar
        mAgentInputBar = new LinearLayout(ctx);
        mAgentInputBar.setOrientation(LinearLayout.HORIZONTAL);
        mAgentInputBar.setGravity(Gravity.CENTER_VERTICAL);
        mAgentInputBar.setPadding(AcidTheme.dp(ctx, 10), AcidTheme.dp(ctx, 6), AcidTheme.dp(ctx, 10), AcidTheme.dp(ctx, 6));

        mBtnAttachFiles = new LinearLayout(ctx);
        mBtnAttachFiles.setOrientation(LinearLayout.HORIZONTAL);
        mBtnAttachFiles.setGravity(Gravity.CENTER);
        int attachSize = AcidTheme.dp(ctx, 34);
        mBtnAttachFiles.setBackground(AcidTheme.pillBg(ctx, AcidTheme.LIGHT_SEARCH_BG, AcidTheme.LIGHT_SEARCH_BORDER, AcidTheme.RADIUS_PILL));
        mIconAttachFiles = new AcidIcons.SvgIconView(ctx, AcidIcons.ICON_PLUS, AcidTheme.LIGHT_MUTED, 18);
        mBtnAttachFiles.addView(mIconAttachFiles);
        mBtnAttachFiles.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                triggerAttachPicker();
            }
        });
        LinearLayout.LayoutParams attachLp = new LinearLayout.LayoutParams(attachSize, attachSize);
        attachLp.rightMargin = AcidTheme.dp(ctx, 6);
        mAgentInputBar.addView(mBtnAttachFiles, attachLp);

        mEtAgentTaskInput = new EditText(ctx);
        mEtAgentTaskInput.setHint(AcidLocale.tr("输入任务指令..."));
        mEtAgentTaskInput.setHintTextColor(AcidTheme.LIGHT_MUTED);
        mEtAgentTaskInput.setTextColor(AcidTheme.LIGHT_TEXT);
        mEtAgentTaskInput.setSingleLine(true);
        mEtAgentTaskInput.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_BODY);
        mEtAgentTaskInput.setPadding(AcidTheme.dp(ctx, 12), AcidTheme.dp(ctx, 6), AcidTheme.dp(ctx, 12), AcidTheme.dp(ctx, 6));
        mEtAgentTaskInput.setBackground(AcidTheme.pillBg(ctx, AcidTheme.LIGHT_SEARCH_BG, AcidTheme.LIGHT_SEARCH_BORDER, AcidTheme.RADIUS_PILL));
        mEtAgentTaskInput.setImeOptions(EditorInfo.IME_ACTION_SEND);
        mEtAgentTaskInput.setOnFocusChangeListener(new View.OnFocusChangeListener() {
            @Override
            public void onFocusChange(View v, boolean hasFocus) {
                if (mHostCallback != null) {
                    mHostCallback.onAgentInputFocusChanged(hasFocus && isShowing());
                }
            }
        });
        mEtAgentTaskInput.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {}

            @Override
            public void afterTextChanged(Editable s) {
                updateSendStopButtonState();
            }
        });
        mEtAgentTaskInput.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            @Override
            public boolean onEditorAction(TextView v, int actionId, KeyEvent event) {
                if (actionId == EditorInfo.IME_ACTION_SEND || actionId == EditorInfo.IME_ACTION_DONE) {
                    if (mAgentLoop != null && mAgentLoop.isRunning() && !hasPendingTextOrAttachments()) {
                        return true; // Avoid killing an active task on accidental empty Enter
                    }
                    triggerAgentSubmitOrStop();
                    return true;
                }
                return false;
            }
        });
        LinearLayout.LayoutParams promptInputLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        promptInputLp.rightMargin = AcidTheme.dp(ctx, 6);
        mAgentInputBar.addView(mEtAgentTaskInput, promptInputLp);

        mBtnAgentSendStop = new AcidIcons.BadgeButton(ctx, AcidIcons.ICON_SEND, "发送", AcidTheme.LIGHT_ACCENT, new OnClickListener() {
            @Override
            public void onClick(View v) {
                triggerAgentSubmitOrStop();
            }
        });
        mAgentInputBar.addView(mBtnAgentSendStop);

        panel.addView(mAgentInputBar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        return panel;
    }

    public void renderSessionChatStream(AcidSessionStore.AgentSession session) {
        if (mChatStreamContainer == null) return;
        mChatStreamContainer.removeAllViews();
        mToolCardHolders.clear();
        mThinkingHolders.clear();
        mAssistantHolders.clear();
        mLoadEarlierHeaderCard = null;
        mTvLoadEarlierSummary = null;
        mEmptyWelcomeCard = null;
        mCurrentRenderedSession = session;

        if (session != null && mTvAgentSessionTitle != null) {
            mTvAgentSessionTitle.setText(formatSessionTitle(session.title));
        }
        if (mTvAgentLoopStatus != null && mAgentLoop != null && !mAgentLoop.isRunning() && !mAgentLoop.isPausedForTakeover()) {
            mTvAgentLoopStatus.setText(AcidLocale.tr(mAgentLoop.getModelStatusDisplay()));
        }
        if (session != null) {
            int tt = session.lastTotalTokens > 0 ? session.lastTotalTokens : (mAgentLoop != null ? mAgentLoop.computeEstimatedTokens(session) : 0);
            updateContextUsage(tt, session.lastPromptTokens, session.lastCachedTokens);
        }

        List<AcidSessionStore.UiMessageItem> snapshot = session != null ? session.getUiItemsSnapshot() : null;
        if (snapshot == null || snapshot.isEmpty()) {
            mRenderedStartIndex = 0;
            addEmptyChatWelcomeCard();
            return;
        }

        int total = snapshot.size();
        if (total <= INITIAL_RECENT_ITEMS_COUNT) {
            mRenderedStartIndex = 0;
            for (int i = 0; i < total; i++) {
                mChatStreamContainer.addView(createUiMessageItemView(snapshot.get(i)));
            }
        } else {
            mRenderedStartIndex = total - INITIAL_RECENT_ITEMS_COUNT;
            mChatStreamContainer.addView(buildLoadEarlierCard(mRenderedStartIndex));
            for (int i = mRenderedStartIndex; i < total; i++) {
                mChatStreamContainer.addView(createUiMessageItemView(snapshot.get(i)));
            }
        }
        scrollChatToBottom();
    }

    private View buildLoadEarlierCard(final int foldedCount) {
        Context ctx = getContext();
        LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        int bg = AcidTheme.subtle(mIsDarkMode);
        int border = AcidTheme.subtleBorder(mIsDarkMode);
        int textCol = AcidTheme.accent(mIsDarkMode);
        int mutedCol = AcidTheme.muted(mIsDarkMode);

        card.setBackground(AcidTheme.cardBorderBg(ctx, bg, border, 1, AcidTheme.RADIUS_CONTROL));
        int padH = AcidTheme.dp(ctx, 12);
        int padV = AcidTheme.dp(ctx, 7);
        card.setPadding(padH, padV, padH, padV);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        lp.topMargin = AcidTheme.dp(ctx, 2);
        lp.bottomMargin = AcidTheme.dp(ctx, 8);
        card.setLayoutParams(lp);

        AcidIcons.SvgIconView icon = new AcidIcons.SvgIconView(ctx, AcidIcons.ICON_HISTORY, textCol, 15);
        card.addView(icon);

        mTvLoadEarlierSummary = new TextView(ctx);
        mTvLoadEarlierSummary.setText(AcidLocale.tr("已折叠 " + foldedCount + " 条更早历史记录 · 点击加载更多"));
        mTvLoadEarlierSummary.setTextColor(mutedCol);
        mTvLoadEarlierSummary.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_FIELD_LABEL);
        mTvLoadEarlierSummary.setTypeface(Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tLp.leftMargin = AcidTheme.dp(ctx, 8);
        card.addView(mTvLoadEarlierSummary, tLp);

        TextView btnAll = new TextView(ctx);
        btnAll.setText(AcidLocale.tr("全部展开"));
        btnAll.setTextColor(AcidTheme.COLOR_BLUE);
        btnAll.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_BADGE);
        int btnPadH = AcidTheme.dp(ctx, 6);
        int btnPadV = AcidTheme.dp(ctx, 2);
        btnAll.setPadding(btnPadH, btnPadV, btnPadH, btnPadV);
        btnAll.setBackground(AcidTheme.pillBg(
            ctx, AcidTheme.softTint(AcidTheme.COLOR_BLUE, 24), AcidTheme.COLOR_BLUE, AcidTheme.RADIUS_BADGE
        ));
        btnAll.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                loadEarlierMessages(true);
            }
        });
        card.addView(btnAll);

        card.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                loadEarlierMessages(false);
            }
        });

        mLoadEarlierHeaderCard = card;
        return card;
    }

    private void loadEarlierMessages(boolean loadAll) {
        if (mCurrentRenderedSession == null || mRenderedStartIndex <= 0) return;
        int nextStart = loadAll ? 0 : Math.max(0, mRenderedStartIndex - LOAD_MORE_BATCH_SIZE);
        int loadCount = mRenderedStartIndex - nextStart;
        if (loadCount <= 0) return;

        List<View> viewsToInsert = new ArrayList<View>();
        List<AcidSessionStore.UiMessageItem> snapshot = mCurrentRenderedSession.getUiItemsSnapshot();
        int safeLimit = Math.min(mRenderedStartIndex, snapshot.size());
        int safeStart = Math.min(nextStart, safeLimit);
        for (int i = safeStart; i < safeLimit; i++) {
            AcidSessionStore.UiMessageItem item = snapshot.get(i);
            viewsToInsert.add(createUiMessageItemView(item));
        }

        int insertIndex = (mLoadEarlierHeaderCard != null) ? 1 : 0;
        for (View v : viewsToInsert) {
            mChatStreamContainer.addView(v, insertIndex++);
        }

        mRenderedStartIndex = nextStart;

        if (mRenderedStartIndex == 0) {
            if (mLoadEarlierHeaderCard != null) {
                mChatStreamContainer.removeView(mLoadEarlierHeaderCard);
                mLoadEarlierHeaderCard = null;
                mTvLoadEarlierSummary = null;
            }
        } else if (mTvLoadEarlierSummary != null) {
            mTvLoadEarlierSummary.setText(AcidLocale.tr("已折叠 " + mRenderedStartIndex + " 条更早历史记录 · 点击加载更多"));
        }
    }

    private static String resolveToolHolderKey(AcidSessionStore.UiMessageItem item) {
        if (item == null) return null;
        if (item.id != null && !item.id.isEmpty()) return item.id;
        return item.toolCallId;
    }

    public void updateUiMessageItem(AcidSessionStore.UiMessageItem item) {
        if (item == null) return;
        String type = item.type != null ? item.type : "";
        if (AcidSessionStore.TYPE_TOOL.equals(type)) {
            String key = resolveToolHolderKey(item);
            if (key != null) {
                ToolCardHolder holder = mToolCardHolders.get(key);
                if (holder != null) {
                    holder.bind(item, mIsDarkMode);
                }
            }
        } else if (AcidSessionStore.TYPE_THINKING.equals(type)) {
            if (item.id != null) {
                ThinkingViewHolder holder = mThinkingHolders.get(item.id);
                if (holder != null) {
                    holder.bind(item);
                }
            }
        } else if (AcidSessionStore.TYPE_ASSISTANT.equals(type)) {
            if (item.id != null) {
                AssistantViewHolder holder = mAssistantHolders.get(item.id);
                if (holder != null) {
                    holder.update(item, mIsDarkMode);
                }
            }
        }
        scrollChatToBottomIfNearBottom();
    }

    private void addEmptyChatWelcomeCard() {
        Context ctx = getContext();
        LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.VERTICAL);
        int cardBg = AcidTheme.raised(mIsDarkMode);
        int borderCol = AcidTheme.raisedBorder(mIsDarkMode);
        int textCol = AcidTheme.text(mIsDarkMode);
        int mutedCol = AcidTheme.muted(mIsDarkMode);

        card.setBackground(AcidTheme.cardBorderBg(ctx, cardBg, borderCol, 1, AcidTheme.RADIUS_CARD));
        int pad = AcidTheme.dp(ctx, 14);
        int padV = AcidTheme.dp(ctx, 12);
        card.setPadding(pad, padV, pad, padV);

        TextView title = new TextView(ctx);
        title.setText(AcidLocale.getString(R.string.agent_welcome_title, "Acid Agent", "Acid Agent"));
        title.setTextColor(textCol);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_HERO);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        card.addView(title);

        TextView desc = new TextView(ctx);
        desc.setText(AcidLocale.getString(
            R.string.agent_welcome_desc,
            "支持网页操控、信息检索、编写脚本与处理本地文件。",
            "Browse pages, automate actions, write scripts, and process local files."
        ));
        desc.setTextColor(mutedCol);
        desc.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
        desc.setPadding(0, AcidTheme.dp(ctx, 4), 0, AcidTheme.dp(ctx, 8));
        card.addView(desc);

        // Quick Start chips (follow current UI language)
        String[] samples = new String[]{
            AcidLocale.getString(R.string.agent_sample_1, "帮我下载网盘里的这个文件", "Download this file from the cloud drive"),
            AcidLocale.getString(R.string.agent_sample_2, "帮我做一个贪吃蛇游戏并直接展示在页面上", "Build a Snake game and display it on the page"),
            AcidLocale.getString(R.string.agent_sample_3, "帮我去掉当前页面上的广告", "Remove ads on the current page"),
            AcidLocale.getString(R.string.agent_sample_4, "帮我下载当前页面上的媒体内容", "Download media from the current page")
        };
        for (final String sample : samples) {
            TextView chip = new TextView(ctx);
            chip.setText("💡 " + sample);
            chip.setTextColor(textCol);
            chip.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
            int pPad = AcidTheme.dp(ctx, 8);
            chip.setPadding(pPad, pPad, pPad, pPad);
            chip.setBackground(AcidTheme.pillBg(ctx, mIsDarkMode ? AcidTheme.DARK_BG : AcidTheme.LIGHT_SEARCH_BG, borderCol, AcidTheme.RADIUS_CONTROL));
            LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            );
            cLp.topMargin = AcidTheme.dp(ctx, 4);
            chip.setLayoutParams(cLp);
            chip.setOnClickListener(new OnClickListener() {
                @Override
                public void onClick(View v) {
                    mEtAgentTaskInput.setText(sample);
                    triggerAgentSubmitOrStop();
                }
            });
            card.addView(chip);
        }

        mEmptyWelcomeCard = card;
        mChatStreamContainer.addView(card);
    }

    public void appendUiMessageItemView(AcidSessionStore.UiMessageItem item, boolean autoScroll) {
        if (mChatStreamContainer == null || item == null) return;
        if (mEmptyWelcomeCard != null) {
            mChatStreamContainer.removeView(mEmptyWelcomeCard);
            mEmptyWelcomeCard = null;
        }

        mChatStreamContainer.addView(createUiMessageItemView(item));

        if (autoScroll) {
            scrollChatToBottom();
        }
    }

    private View createUiMessageItemView(AcidSessionStore.UiMessageItem item) {
        String type = item.type != null ? item.type : AcidSessionStore.TYPE_ASSISTANT;
        if (AcidSessionStore.TYPE_USER.equals(type)) {
            return buildUserBubbleView(item);
        } else if (AcidSessionStore.TYPE_THINKING.equals(type)) {
            ThinkingViewHolder holder = buildThinkingCardViewHolder(item);
            if (item.id != null && !item.id.isEmpty()) {
                mThinkingHolders.put(item.id, holder);
            }
            return holder.rootView;
        } else if (AcidSessionStore.TYPE_TOOL.equals(type)) {
            ToolCardHolder holder = new ToolCardHolder(getContext());
            holder.bind(item, mIsDarkMode);
            String key = resolveToolHolderKey(item);
            if (key != null && !key.isEmpty()) {
                mToolCardHolders.put(key, holder);
            }
            return holder.rootView;
        } else if (AcidSessionStore.TYPE_ERROR.equals(type)) {
            return buildErrorBubbleView(item);
        } else {
            AssistantViewHolder holder = buildAssistantViewHolder(item);
            if (item.id != null && !item.id.isEmpty()) {
                mAssistantHolders.put(item.id, holder);
            }
            return holder.cardView;
        }
    }

    private View buildUserBubbleView(AcidSessionStore.UiMessageItem item) {
        Context ctx = getContext();
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.END);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        rowLp.topMargin = AcidTheme.dp(ctx, 6);
        rowLp.bottomMargin = AcidTheme.dp(ctx, 6);
        row.setLayoutParams(rowLp);

        LinearLayout bubbleCard = new LinearLayout(ctx);
        bubbleCard.setOrientation(LinearLayout.VERTICAL);
        int padH = AcidTheme.dp(ctx, 12);
        int padV = AcidTheme.dp(ctx, 8);
        bubbleCard.setPadding(padH, padV, padH, padV);
        bubbleCard.setBackground(AcidTheme.pillBg(ctx, AcidTheme.COLOR_BLUE, 0, AcidTheme.RADIUS_CARD));

        if (item.attachments != null && !item.attachments.isEmpty()) {
            File wsDir = mAgentLoop != null ? mAgentLoop.getWorkspaceDir() : null;
            for (int i = 0; i < item.attachments.size(); i++) {
                final AgentAttachmentHelper.AttachmentItem att = item.attachments.get(i);
                if (att == null) continue;
                LinearLayout attRow = new LinearLayout(ctx);
                attRow.setOrientation(LinearLayout.HORIZONTAL);
                attRow.setGravity(Gravity.CENTER_VERTICAL);
                attRow.setPadding(AcidTheme.dp(ctx, 7), AcidTheme.dp(ctx, 5), AcidTheme.dp(ctx, 8), AcidTheme.dp(ctx, 5));
                attRow.setBackground(AcidTheme.pillBg(
                    ctx, Color.argb(46, 255, 255, 255), Color.argb(72, 255, 255, 255), AcidTheme.RADIUS_CONTROL
                ));

                if (att.isImage && wsDir != null && !att.relativePath.isEmpty()) {
                    Bitmap thumb = loadCachedThumb(new File(wsDir, att.relativePath), AcidTheme.dp(ctx, 36));
                    if (thumb != null) {
                        ImageView iv = new ImageView(ctx);
                        iv.setImageBitmap(thumb);
                        iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
                        LinearLayout.LayoutParams ivLp = new LinearLayout.LayoutParams(AcidTheme.dp(ctx, 34), AcidTheme.dp(ctx, 34));
                        ivLp.rightMargin = AcidTheme.dp(ctx, 7);
                        attRow.addView(iv, ivLp);
                    } else {
                        AcidIcons.SvgIconView ic = new AcidIcons.SvgIconView(ctx, AcidIcons.ICON_FILE_IMAGE, Color.WHITE, 18);
                        LinearLayout.LayoutParams icLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                        icLp.rightMargin = AcidTheme.dp(ctx, 6);
                        attRow.addView(ic, icLp);
                    }
                } else {
                    int iconId = AgentAttachmentHelper.resolveIconForAttachment(att);
                    AcidIcons.SvgIconView ic = new AcidIcons.SvgIconView(ctx, iconId, Color.WHITE, 18);
                    LinearLayout.LayoutParams icLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                    icLp.rightMargin = AcidTheme.dp(ctx, 6);
                    attRow.addView(ic, icLp);
                }

                LinearLayout metaCol = new LinearLayout(ctx);
                metaCol.setOrientation(LinearLayout.VERTICAL);
                TextView tvName = new TextView(ctx);
                tvName.setText(att.displayName);
                tvName.setTextColor(Color.WHITE);
                tvName.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
                tvName.setTypeface(Typeface.DEFAULT_BOLD);
                tvName.setSingleLine(true);
                tvName.setEllipsize(TextUtils.TruncateAt.MIDDLE);
                tvName.setMaxWidth(AcidTheme.dp(ctx, 185));
                metaCol.addView(tvName);

                TextView tvSize = new TextView(ctx);
                tvSize.setText(AgentAttachmentHelper.formatFileSize(att.sizeBytes));
                tvSize.setTextColor(Color.argb(210, 255, 255, 255));
                tvSize.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_BADGE);
                metaCol.addView(tvSize);
                attRow.addView(metaCol);

                attRow.setOnClickListener(new OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        if (!att.relativePath.isEmpty()) {
                            AcidFeedback.info(getContext(), AcidLocale.tr("工作区路径: ") + att.relativePath);
                        }
                    }
                });

                LinearLayout.LayoutParams attLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                );
                attLp.bottomMargin = (i < item.attachments.size() - 1 || (item.text != null && !item.text.isEmpty()))
                    ? AcidTheme.dp(ctx, 5) : 0;
                bubbleCard.addView(attRow, attLp);
            }
        }

        if (item.text != null && !item.text.isEmpty()) {
            TextView bubbleText = new TextView(ctx);
            bubbleText.setText(item.text);
            bubbleText.setTextColor(Color.WHITE);
            bubbleText.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_BODY);
            bubbleText.setMaxWidth(AcidTheme.dp(ctx, 260));
            bubbleText.setTextIsSelectable(true);
            AcidMarkdownView.attachSelectableTouchDisallow(bubbleText);
            bubbleCard.addView(bubbleText, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ));
        }

        row.addView(bubbleCard, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ));
        return row;
    }

    private ThinkingViewHolder buildThinkingCardViewHolder(AcidSessionStore.UiMessageItem item) {
        Context ctx = getContext();
        final LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.VERTICAL);
        int bg = AcidTheme.thinkingBg(mIsDarkMode);
        int border = AcidTheme.thinkingBorder(mIsDarkMode);
        int muted = AcidTheme.muted(mIsDarkMode);

        card.setBackground(AcidTheme.cardBorderBg(ctx, bg, border, 1, AcidTheme.RADIUS_CONTROL));
        int padH = AcidTheme.dp(ctx, 10);
        int padV = AcidTheme.dp(ctx, 6);
        card.setPadding(padH, padV, padH, padV);
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        cardLp.bottomMargin = AcidTheme.dp(ctx, 5);
        card.setLayoutParams(cardLp);

        LinearLayout head = new LinearLayout(ctx);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);

        AcidIcons.SvgIconView icon = new AcidIcons.SvgIconView(ctx, AcidIcons.ICON_AGENT, muted, 13);
        head.addView(icon);

        final TextView title = new TextView(ctx);
        title.setTextColor(muted);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tLp.leftMargin = AcidTheme.dp(ctx, 6);
        head.addView(title, tLp);

        final AcidIcons.SvgIconView chevron = new AcidIcons.SvgIconView(
            ctx,
            AcidIcons.ICON_CHEVRON_DOWN,
            muted,
            14
        );
        head.addView(chevron);
        card.addView(head);

        final TextView body = new TextView(ctx);
        body.setTextColor(muted);
        body.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_FIELD_LABEL);
        body.setPadding(0, AcidTheme.dp(ctx, 6), 0, AcidTheme.dp(ctx, 2));
        body.setTextIsSelectable(true);
        card.addView(body);

        final ThinkingViewHolder holder = new ThinkingViewHolder(card, title, body, chevron, item.isRunning);
        holder.bind(item);

        head.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                holder.toggleExpanded();
            }
        });

        return holder;
    }

    private AssistantViewHolder buildAssistantViewHolder(AcidSessionStore.UiMessageItem item) {
        Context ctx = getContext();
        LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.VERTICAL);
        int bg = AcidTheme.raised(mIsDarkMode);
        int border = AcidTheme.raisedBorder(mIsDarkMode);

        card.setBackground(AcidTheme.cardBorderBg(ctx, bg, border, 1, AcidTheme.RADIUS_CARD));
        int padH = AcidTheme.dp(ctx, 12);
        int padTop = AcidTheme.dp(ctx, 10);
        int padBot = AcidTheme.dp(ctx, 8);
        card.setPadding(padH, padTop, padH, padBot);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        lp.topMargin = AcidTheme.dp(ctx, 4);
        lp.bottomMargin = AcidTheme.dp(ctx, 6);
        card.setLayoutParams(lp);

        TextView streamingTv = new TextView(ctx);
        streamingTv.setTextColor(AcidTheme.markdownText(mIsDarkMode));
        streamingTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_BODY);
        streamingTv.setLineSpacing(0f, 1.25f);
        streamingTv.setTextIsSelectable(true);
        AcidMarkdownView.attachSelectableTouchDisallow(streamingTv);
        streamingTv.setText(item.text != null ? item.text : "");

        final Context finalCtx = ctx;
        final AcidSessionStore.UiMessageItem finalItem = item;
        card.setOnLongClickListener(new View.OnLongClickListener() {
            @Override
            public boolean onLongClick(View v) {
                if (finalItem != null && finalItem.text != null && !finalItem.text.isEmpty()) {
                    AcidIo.copyToClipboard(finalCtx, "agent_reply", finalItem.text, "已复制回答内容到剪贴板");
                    return true;
                }
                return false;
            }
        });

        if (item.isRunning) {
            card.addView(streamingTv);
            return new AssistantViewHolder(card, streamingTv, false);
        } else {
            AcidMarkdownView.renderInto(card, item.text != null ? item.text : "", mIsDarkMode);
            return new AssistantViewHolder(card, streamingTv, true);
        }
    }

    private View buildErrorBubbleView(AcidSessionStore.UiMessageItem item) {
        Context ctx = getContext();
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        int bg = AcidTheme.errorBg(mIsDarkMode);
        int border = AcidTheme.COLOR_RED;
        row.setBackground(AcidTheme.cardBorderBg(ctx, bg, border, 1, AcidTheme.RADIUS_CONTROL));
        int pad = AcidTheme.dp(ctx, 10);
        row.setPadding(pad, pad, pad, pad);
        LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        rLp.topMargin = AcidTheme.dp(ctx, 6);
        rLp.bottomMargin = AcidTheme.dp(ctx, 6);
        row.setLayoutParams(rLp);

        AcidIcons.SvgIconView icon = new AcidIcons.SvgIconView(ctx, AcidIcons.ICON_CLOSE, AcidTheme.COLOR_RED, 16);
        row.addView(icon);

        TextView errTv = new TextView(ctx);
        errTv.setText(AcidLocale.tr(item.text));
        errTv.setTextColor(AcidTheme.COLOR_RED);
        errTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_BODY);
        errTv.setTextIsSelectable(true);
        AcidMarkdownView.attachSelectableTouchDisallow(errTv);
        LinearLayout.LayoutParams eLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        eLp.leftMargin = AcidTheme.dp(ctx, 8);
        row.addView(errTv, eLp);

        return row;
    }

    static final class ThinkingCollapseState {
        boolean wasRunning;
        boolean expanded;
        boolean userCollapsedWhileRunning;

        ThinkingCollapseState(boolean initialRunning) {
            this.wasRunning = initialRunning;
            this.expanded = initialRunning;
            this.userCollapsedWhileRunning = false;
        }

        void onUserToggle() {
            expanded = !expanded;
            if (wasRunning) {
                userCollapsedWhileRunning = !expanded;
            }
        }

        void onBind(boolean isRunning) {
            if (isRunning) {
                if (!wasRunning) {
                    wasRunning = true;
                    userCollapsedWhileRunning = false;
                    expanded = true;
                } else if (!userCollapsedWhileRunning) {
                    expanded = true;
                }
            } else {
                if (wasRunning) {
                    wasRunning = false;
                    userCollapsedWhileRunning = false;
                    expanded = false;
                }
            }
        }
    }

    private static class ThinkingViewHolder {
        public final View rootView;
        private final TextView mTitleView;
        private final TextView mBodyView;
        private final AcidIcons.SvgIconView mChevron;
        private final ThinkingCollapseState mState;

        public ThinkingViewHolder(
            View root,
            TextView title,
            TextView body,
            AcidIcons.SvgIconView chevron,
            boolean initialRunning
        ) {
            this.rootView = root;
            this.mTitleView = title;
            this.mBodyView = body;
            this.mChevron = chevron;
            this.mState = new ThinkingCollapseState(initialRunning);
        }

        public void toggleExpanded() {
            mState.onUserToggle();
            applyExpandedVisual();
        }

        public void bind(AcidSessionStore.UiMessageItem item) {
            String rawText = item.text != null ? item.text : "";
            if ("null".equals(rawText.trim())) {
                rawText = "";
            }
            mState.onBind(item.isRunning);
            if (!item.isRunning && rawText.trim().isEmpty()) {
                rootView.setVisibility(View.GONE);
                return;
            }
            rootView.setVisibility(View.VISIBLE);
            mBodyView.setText(rawText);
            if (item.isRunning) {
                String preview = AgentBannerView.extractSingleLineTail(rawText, 36);
                mTitleView.setText(AcidLocale.tr(preview.isEmpty() ? "思考中..." : ("思考中 · " + preview)));
            } else {
                String preview = AgentBannerView.extractSingleLineHead(rawText, 36);
                mTitleView.setText(AcidLocale.tr("思考过程 · " + preview));
            }
            applyExpandedVisual();
        }

        private void applyExpandedVisual() {
            mBodyView.setVisibility(mState.expanded ? View.VISIBLE : View.GONE);
            mChevron.setIcon(mState.expanded ? AcidIcons.ICON_CHEVRON_UP : AcidIcons.ICON_CHEVRON_DOWN);
        }
    }

    private static class AssistantViewHolder {
        public final LinearLayout cardView;
        private final TextView mStreamingTextView;
        private boolean mRenderedFinalMarkdown;

        public AssistantViewHolder(LinearLayout card, TextView streamingTv, boolean isFinal) {
            this.cardView = card;
            this.mStreamingTextView = streamingTv;
            this.mRenderedFinalMarkdown = isFinal;
        }

        public void update(AcidSessionStore.UiMessageItem item, boolean isDarkMode) {
            String text = item.text != null ? item.text : "";
            if (item.isRunning) {
                mRenderedFinalMarkdown = false;
                if (mStreamingTextView != null) {
                    if (mStreamingTextView.getParent() != cardView) {
                        if (mStreamingTextView.getParent() instanceof ViewGroup) {
                            ((ViewGroup) mStreamingTextView.getParent()).removeView(mStreamingTextView);
                        }
                        cardView.removeAllViews();
                        cardView.addView(mStreamingTextView);
                    }
                    mStreamingTextView.setText(text);
                    mStreamingTextView.setVisibility(View.VISIBLE);
                }
            } else {
                if (!mRenderedFinalMarkdown) {
                    mRenderedFinalMarkdown = true;
                    AcidMarkdownView.renderInto(cardView, text, isDarkMode);
                }
            }
        }
    }

    private class ToolCardHolder {
        public final LinearLayout rootView;
        private final AcidIcons.SvgIconView mToolIcon;
        private final TextView mTvToolName;
        private final TextView mTvSummary;
        private final TextView mTvStatusBadge;
        private final AcidIcons.SvgIconView mChevron;
        private final LinearLayout mDetailContainer;
        private final TextView mLblArgs;
        private final TextView mLblRes;
        private final TextView mTvArgsCode;
        private final TextView mTvResultCode;

        public ToolCardHolder(Context ctx) {
            rootView = new LinearLayout(ctx);
            rootView.setOrientation(LinearLayout.VERTICAL);
            LinearLayout.LayoutParams rootLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            );
            rootLp.bottomMargin = AcidTheme.dp(ctx, 5);
            rootView.setLayoutParams(rootLp);

            LinearLayout header = new LinearLayout(ctx);
            header.setOrientation(LinearLayout.HORIZONTAL);
            header.setGravity(Gravity.CENTER_VERTICAL);
            int padH = AcidTheme.dp(ctx, 10);
            int padV = AcidTheme.dp(ctx, 7);
            header.setPadding(padH, padV, padH, padV);

            mToolIcon = new AcidIcons.SvgIconView(ctx, AcidIcons.ICON_GLOBE, AcidTheme.LIGHT_ACCENT, 14);
            header.addView(mToolIcon);

            mTvToolName = new TextView(ctx);
            mTvToolName.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
            mTvToolName.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
            LinearLayout.LayoutParams nameLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            );
            nameLp.leftMargin = AcidTheme.dp(ctx, 5);
            header.addView(mTvToolName, nameLp);

            mTvSummary = new TextView(ctx);
            mTvSummary.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
            mTvSummary.setSingleLine(true);
            mTvSummary.setEllipsize(TextUtils.TruncateAt.END);
            LinearLayout.LayoutParams sumLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            sumLp.leftMargin = AcidTheme.dp(ctx, 6);
            sumLp.rightMargin = AcidTheme.dp(ctx, 6);
            header.addView(mTvSummary, sumLp);

            mTvStatusBadge = new TextView(ctx);
            mTvStatusBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_MICRO);
            mTvStatusBadge.setTypeface(Typeface.DEFAULT_BOLD);
            int pPadH = AcidTheme.dp(ctx, 6);
            int pPadV = AcidTheme.dp(ctx, 2);
            mTvStatusBadge.setPadding(pPadH, pPadV, pPadH, pPadV);
            header.addView(mTvStatusBadge);

            mChevron = new AcidIcons.SvgIconView(ctx, AcidIcons.ICON_CHEVRON_DOWN, AcidTheme.LIGHT_MUTED, 14);
            LinearLayout.LayoutParams chLp = new LinearLayout.LayoutParams(AcidTheme.dp(ctx, 14), AcidTheme.dp(ctx, 14));
            chLp.leftMargin = AcidTheme.dp(ctx, 4);
            header.addView(mChevron, chLp);

            rootView.addView(header);

            // Expandable detail box
            mDetailContainer = new LinearLayout(ctx);
            mDetailContainer.setOrientation(LinearLayout.VERTICAL);
            mDetailContainer.setPadding(AcidTheme.dp(ctx, 10), AcidTheme.dp(ctx, 4), AcidTheme.dp(ctx, 10), AcidTheme.dp(ctx, 8));
            mDetailContainer.setVisibility(View.GONE);

            mLblArgs = new TextView(ctx);
            mLblArgs.setText(AcidLocale.tr("参数"));
            mLblArgs.setTextColor(AcidTheme.LIGHT_MUTED);
            mLblArgs.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_BADGE);
            mLblArgs.setTypeface(Typeface.DEFAULT_BOLD);
            mDetailContainer.addView(mLblArgs);

            mTvArgsCode = new TextView(ctx);
            mTvArgsCode.setTypeface(Typeface.MONOSPACE);
            mTvArgsCode.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_BADGE);
            mTvArgsCode.setTextColor(AcidTheme.DARK_CODE_TEXT);
            mTvArgsCode.setPadding(AcidTheme.dp(ctx, 8), AcidTheme.dp(ctx, 6), AcidTheme.dp(ctx, 8), AcidTheme.dp(ctx, 6));
            mTvArgsCode.setTextIsSelectable(true);
            LinearLayout.LayoutParams argsLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            );
            argsLp.topMargin = AcidTheme.dp(ctx, 3);
            argsLp.bottomMargin = AcidTheme.dp(ctx, 6);
            mDetailContainer.addView(mTvArgsCode, argsLp);

            mLblRes = new TextView(ctx);
            mLblRes.setText(AcidLocale.tr("结果"));
            mLblRes.setTextColor(AcidTheme.LIGHT_MUTED);
            mLblRes.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_BADGE);
            mLblRes.setTypeface(Typeface.DEFAULT_BOLD);
            mDetailContainer.addView(mLblRes);

            mTvResultCode = new TextView(ctx);
            mTvResultCode.setTypeface(Typeface.MONOSPACE);
            mTvResultCode.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_BADGE);
            mTvResultCode.setTextColor(AcidTheme.COLOR_CODE_SUCCESS);
            mTvResultCode.setPadding(AcidTheme.dp(ctx, 8), AcidTheme.dp(ctx, 6), AcidTheme.dp(ctx, 8), AcidTheme.dp(ctx, 6));
            mTvResultCode.setTextIsSelectable(true);
            LinearLayout.LayoutParams resLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            );
            resLp.topMargin = AcidTheme.dp(ctx, 3);
            mDetailContainer.addView(mTvResultCode, resLp);

            rootView.addView(mDetailContainer);

            header.setOnClickListener(new OnClickListener() {
                @Override
                public void onClick(View v) {
                    boolean expand = (mDetailContainer.getVisibility() != View.VISIBLE);
                    mDetailContainer.setVisibility(expand ? View.VISIBLE : View.GONE);
                    mChevron.setIcon(expand ? AcidIcons.ICON_CHEVRON_UP : AcidIcons.ICON_CHEVRON_DOWN);
                }
            });
        }

        public void bind(AcidSessionStore.UiMessageItem item, boolean dark) {
            Context ctx = getContext();
            int cardBg = AcidTheme.raised(dark);
            int borderCol = AcidTheme.raisedBorder(dark);
            int textCol = AcidTheme.text(dark);
            int mutedCol = AcidTheme.muted(dark);
            int accent = AcidTheme.accent(dark);

            rootView.setBackground(AcidTheme.cardBorderBg(ctx, cardBg, borderCol, 1, AcidTheme.RADIUS_CONTROL));

            String tName = item.toolName != null ? item.toolName : "tool";
            int iconId = AcidIcons.ICON_GLOBE;
            int toolColor = accent;
            if ("bash".equals(tName)) {
                iconId = AcidIcons.ICON_TERMINAL;
                toolColor = AcidTheme.COLOR_PURPLE;
            } else if ("read".equals(tName) || "write".equals(tName) || "edit".equals(tName)) {
                iconId = AcidIcons.ICON_FILE;
                toolColor = AcidTheme.COLOR_BLUE;
            }
            mToolIcon.setIcon(iconId);
            mToolIcon.setColor(toolColor);

            mTvToolName.setText(tName);
            mTvToolName.setTextColor(toolColor);

            String summaryText = item.toolSummary != null ? item.toolSummary : "";
            if (summaryText.startsWith("加载技能 · ")
                    || summaryText.startsWith("生成参数中 (")
                    || "正在准备参数...".equals(summaryText)) {
                summaryText = AcidLocale.tr(summaryText);
            }
            mTvSummary.setText(summaryText);
            mTvSummary.setTextColor(textCol);

            if (item.isRunning) {
                mTvStatusBadge.setText(AcidLocale.tr("执行中"));
                mTvStatusBadge.setTextColor(AcidTheme.COLOR_AMBER);
                mTvStatusBadge.setBackground(AcidTheme.pillBg(
                    ctx, AcidTheme.softTint(AcidTheme.COLOR_AMBER, 30), AcidTheme.COLOR_AMBER, AcidTheme.RADIUS_BADGE
                ));
            } else if (item.isError) {
                int errCol = AcidTheme.COLOR_RED;
                mTvStatusBadge.setText(AcidLocale.tr("失败"));
                mTvStatusBadge.setTextColor(errCol);
                mTvStatusBadge.setBackground(AcidTheme.pillBg(
                    ctx, AcidTheme.softTint(errCol, 30), errCol, AcidTheme.RADIUS_BADGE
                ));
            } else {
                mTvStatusBadge.setText(AcidLocale.tr("完成"));
                mTvStatusBadge.setTextColor(accent);
                mTvStatusBadge.setBackground(AcidTheme.pillBg(
                    ctx, AcidTheme.softTint(accent, 26), 0, AcidTheme.RADIUS_BADGE
                ));
            }

            mChevron.setColor(mutedCol);
            mLblArgs.setTextColor(mutedCol);
            mLblRes.setTextColor(mutedCol);
            mTvArgsCode.setBackground(AcidTheme.pillBg(ctx, AcidTheme.codeBlockBg(dark), AcidTheme.codeBlockBorder(dark), AcidTheme.RADIUS_BADGE));
            mTvResultCode.setBackground(AcidTheme.pillBg(ctx, AcidTheme.codeBlockBg(dark), AcidTheme.codeBlockBorder(dark), AcidTheme.RADIUS_BADGE));
            mTvArgsCode.setText(item.toolArgsJson != null ? item.toolArgsJson : "{}");
            String resText = item.toolResult != null ? item.toolResult : "";
            if ("正在执行...".equals(resText)
                || "正在生成调用参数...".equals(resText)
                || "[流式传输中断]".equals(resText)
                || "[任务已由用户手动停止]".equals(resText)
                || "[用户接管，任务等待]".equals(resText)
                || "[已收到新指令]".equals(resText)
                || "[执行结束]".equals(resText)) {
                resText = AcidLocale.tr(resText);
            }
            if (resText.length() > 3500) {
                resText = resText.substring(0, 3500) + (AcidLocale.isEn()
                    ? ("\n... [Truncated, " + item.toolResult.length() + " chars total]")
                    : ("\n... [内容已截断，共 " + item.toolResult.length() + " 字符]"));
            }
            mTvResultCode.setText(resText);
        }
    }

    private void scrollChatToBottom() {
        if (mChatScrollView == null || !isShowing()) return;
        mChatScrollView.post(new Runnable() {
            @Override
            public void run() {
                if (mChatScrollView == null || !isShowing()) return;
                View content = mChatScrollView.getChildAt(0);
                if (content == null) return;
                int targetY = Math.max(0, content.getHeight() - mChatScrollView.getHeight());
                // Scroll without fullScroll(FOCUS_DOWN), which steals View focus onto selectable TextViews
                mChatScrollView.scrollTo(0, targetY);
            }
        });
    }

    private void scrollChatToBottomIfNearBottom() {
        if (mChatScrollView == null || !isShowing()) return;
        View content = mChatScrollView.getChildAt(0);
        if (content == null) {
            scrollChatToBottom();
            return;
        }
        int scrollY = mChatScrollView.getScrollY();
        int viewHeight = mChatScrollView.getHeight();
        int contentHeight = content.getBottom();
        // Auto-follow stream only when user is within 120dp of bottom; preserves scroll if user inspected history
        int threshold = Math.round(120 * getResources().getDisplayMetrics().density);
        if (contentHeight - (scrollY + viewHeight) <= threshold) {
            scrollChatToBottom();
        }
    }

    private static String formatSessionTitle(String title) {
        if (title == null || title.isEmpty() || "新对话".equals(title)) {
            return AcidLocale.tr("新对话");
        }
        return title;
    }

    public void onLoopStateChanged(boolean running, boolean pausedForTakeover, int step) {
        if (step > 0) {
            mLastLoopStep = step;
        }
        int effectiveStep = mLastLoopStep > 0 ? mLastLoopStep : 1;
        int accent = AcidTheme.accent(mIsDarkMode);
        int muted = AcidTheme.muted(mIsDarkMode);
        int yellow = AcidTheme.COLOR_AMBER;

        if (mTvAgentLoopStatus != null) {
            if (running) {
                mTvAgentLoopStatus.setText(AcidLocale.tr("运行中 · Step " + effectiveStep));
                mTvAgentLoopStatus.setTextColor(yellow);
            } else if (pausedForTakeover) {
                mTvAgentLoopStatus.setText(AcidLocale.tr("等待人工接管协助"));
                mTvAgentLoopStatus.setTextColor(AcidTheme.COLOR_AMBER);
            } else {
                mTvAgentLoopStatus.setText(mAgentLoop != null ? AcidLocale.tr(mAgentLoop.getModelStatusDisplay()) : "");
                mTvAgentLoopStatus.setTextColor(muted);
            }
        }
        if (mTvAgentSessionTitle != null && mAgentLoop != null && mAgentLoop.getActiveSession() != null) {
            mTvAgentSessionTitle.setText(formatSessionTitle(mAgentLoop.getActiveSession().title));
        }
        updateSendStopButtonState();

        boolean isWorking = running || pausedForTakeover;
        updateAttachButtonAppearance();
        if (mBtnSessions != null) mBtnSessions.setVisibility(isWorking ? View.GONE : View.VISIBLE);
        if (mBtnNewSession != null) mBtnNewSession.setVisibility(isWorking ? View.GONE : View.VISIBLE);
        if (mBtnModelConfig != null) mBtnModelConfig.setVisibility(isWorking ? View.GONE : View.VISIBLE);
        if (mContextUsagePill != null) {
            mContextUsagePill.setVisibility(isWorking ? View.VISIBLE : View.GONE);
            if (isWorking && mAgentLoop != null && mAgentLoop.getActiveSession() != null) {
                AcidSessionStore.AgentSession s = mAgentLoop.getActiveSession();
                int tt = s.lastTotalTokens > 0 ? s.lastTotalTokens : mAgentLoop.computeEstimatedTokens(s);
                updateContextUsage(tt, s.lastPromptTokens, s.lastCachedTokens);
            }
        }
    }

    public void updateContextUsage(int totalTokens, int promptTokens, int cachedTokens) {
        mLastTotalTokens = totalTokens;
        mLastPromptTokens = promptTokens;
        mLastCachedTokens = cachedTokens;

        if (mTvContextUsageText == null) return;
        float pct = (totalTokens / 1000000.0f) * 100.0f;
        String tokenStr = totalTokens >= 1000
            ? String.format(java.util.Locale.US, "%.1fk", totalTokens / 1000.0)
            : String.valueOf(totalTokens);

        float hitRate = promptTokens > 0 ? ((cachedTokens * 100.0f) / promptTokens) : 0f;
        String hitStr = String.format(java.util.Locale.US, "%.0f%%", hitRate);

        String display = tokenStr + "/1M (" + String.format(java.util.Locale.US, "%.1f%%", pct) + ")"
            + (AcidLocale.isEn() ? " · Cache " : " · 缓存 ") + hitStr;
        mTvContextUsageText.setText(display);
    }

    public void refreshLanguage() {
        int accent = AcidTheme.accent(mIsDarkMode);
        if (mBtnSessions != null) {
            mBtnSessions.update(AcidIcons.ICON_CHAT_LIST, "会话", AcidTheme.COLOR_BLUE);
        }
        if (mBtnNewSession != null) {
            mBtnNewSession.update(AcidIcons.ICON_PLUS, "新对话", accent);
        }
        if (mEtAgentTaskInput != null) {
            mEtAgentTaskInput.setHint(AcidLocale.tr("输入任务指令..."));
        }
        if (mAgentLoop != null && mAgentLoop.getActiveSession() != null) {
            renderSessionChatStream(mAgentLoop.getActiveSession());
        }
        boolean running = mAgentLoop != null && mAgentLoop.isRunning();
        boolean paused = mAgentLoop != null && mAgentLoop.isPausedForTakeover();
        onLoopStateChanged(running, paused, mLastLoopStep);
    }

    private void triggerAttachPicker() {
        if (mAgentLoop != null && (mAgentLoop.isRunning() || mAgentLoop.isPausedForTakeover())) {
            AcidFeedback.warn(getContext(), "任务执行或接管中，暂不支持添加新附件");
            return;
        }
        if (mPendingAttachments.size() >= AgentAttachmentHelper.MAX_ATTACHMENTS) {
            AcidFeedback.warn(getContext(), "单次最多上传 " + AgentAttachmentHelper.MAX_ATTACHMENTS + " 个附件");
            return;
        }
        if (mHostCallback != null) {
            mHostCallback.onPickAgentAttachments(mPendingAttachments.size());
        }
    }

    public void clearPendingAttachments(boolean deleteFiles) {
        mPendingGeneration++;
        if (mActiveImportHandle != null) {
            mActiveImportHandle.cancel();
            mActiveImportHandle = null;
        }
        mIsImportingAttachments = false;
        if (deleteFiles && mAgentLoop != null) {
            File wsDir = mAgentLoop.getWorkspaceDir();
            for (AgentAttachmentHelper.AttachmentItem att : mPendingAttachments) {
                AgentAttachmentHelper.deletePendingUploadIfSafe(wsDir, att);
            }
        }
        mPendingAttachments.clear();
        renderPendingAttachmentsBar();
    }

    public void handleAttachmentPickerResult(int resultCode, Intent data) {
        if (resultCode != android.app.Activity.RESULT_OK) {
            return;
        }
        if (data == null) {
            AcidFeedback.warn(getContext(), "未获取到所选文件，请重试");
            return;
        }
        if (mAgentLoop == null) {
            return;
        }
        final AgentAttachmentHelper.LimitedSelection<Uri> selection = AgentAttachmentHelper.extractPickerUris(
            getContext(),
            data,
            mPendingAttachments.size()
        );
        if (selection.trimmedCount > 0) {
            AcidFeedback.warn(
                getContext(),
                "单次最多上传 " + AgentAttachmentHelper.MAX_ATTACHMENTS + " 个附件"
                    + (selection.accepted.isEmpty() ? "" : "，已保留前 " + selection.accepted.size() + " 个")
            );
        }
        if (selection.accepted.isEmpty()) {
            if (selection.trimmedCount == 0) {
                AcidFeedback.warn(getContext(), "未能读取所选文件，请重试");
            }
            return;
        }
        final File wsDir = mAgentLoop.getWorkspaceDir();
        if (wsDir == null) {
            AcidFeedback.warn(getContext(), "工作区目录不可用，无法附加文件");
            return;
        }
        final int targetGen = mPendingGeneration;
        if (mActiveImportHandle != null) {
            mActiveImportHandle.cancel();
        }
        mIsImportingAttachments = true;
        renderPendingAttachmentsBar();

        final Context appCtx = getContext().getApplicationContext();
        mActiveImportHandle = AcidAsync.run(
            new AcidAsync.Task<AgentAttachmentHelper.ImportBatchResult>() {
                @Override
                public AgentAttachmentHelper.ImportBatchResult execute() {
                    return AgentAttachmentHelper.importUrisToWorkspace(appCtx, wsDir, selection.accepted);
                }
            },
            new AcidAsync.Callback<AgentAttachmentHelper.ImportBatchResult>() {
                @Override
                public void onSuccess(AgentAttachmentHelper.ImportBatchResult result) {
                    mIsImportingAttachments = false;
                    if (targetGen != mPendingGeneration) {
                        if (result != null) {
                            for (AgentAttachmentHelper.AttachmentItem stale : result.imported) {
                                AgentAttachmentHelper.deletePendingUploadIfSafe(wsDir, stale);
                            }
                        }
                        renderPendingAttachmentsBar();
                        return;
                    }
                    if (result != null && !result.imported.isEmpty()) {
                        AgentAttachmentHelper.LimitedSelection<AgentAttachmentHelper.AttachmentItem> capped =
                            AgentAttachmentHelper.clampToMaxAttachments(result.imported, mPendingAttachments.size());
                        mPendingAttachments.addAll(capped.accepted);
                        if (capped.trimmedCount > 0) {
                            for (int i = capped.accepted.size(); i < result.imported.size(); i++) {
                                AgentAttachmentHelper.deletePendingUploadIfSafe(wsDir, result.imported.get(i));
                            }
                            AcidFeedback.warn(getContext(), "单次最多上传 " + AgentAttachmentHelper.MAX_ATTACHMENTS + " 个附件");
                        }
                        if (!capped.accepted.isEmpty() && !isShowing()) {
                            show();
                        }
                    }
                    if (result != null && !result.errors.isEmpty()) {
                        AcidFeedback.warn(getContext(), result.errors.get(0));
                    }
                    renderPendingAttachmentsBar();
                }

                @Override
                public void onError(Exception error) {
                    mIsImportingAttachments = false;
                    AcidFeedback.warn(getContext(), "读取所选文件失败: " + (error != null ? error.getMessage() : ""));
                    renderPendingAttachmentsBar();
                }
            }
        );
    }

    private Bitmap loadCachedThumb(File file, int targetPx) {
        if (file == null || !file.exists()) return null;
        String key = file.getAbsolutePath() + ":" + targetPx;
        Bitmap cached = mAttachmentThumbCache.get(key);
        if (cached != null && !cached.isRecycled()) {
            return cached;
        }
        Bitmap decoded = AgentAttachmentHelper.decodeThumbnailBitmap(file, targetPx);
        if (decoded != null) {
            if (mAttachmentThumbCache.size() > 32) {
                mAttachmentThumbCache.clear();
            }
            mAttachmentThumbCache.put(key, decoded);
        }
        return decoded;
    }

    private void updateAttachButtonAppearance() {
        if (mBtnAttachFiles == null || mIconAttachFiles == null) return;
        Context ctx = getContext();
        boolean isWorking = mAgentLoop != null && (mAgentLoop.isRunning() || mAgentLoop.isPausedForTakeover());
        int accent = AcidTheme.accent(mIsDarkMode);
        int bg = AcidTheme.searchBg(mIsDarkMode);
        int border = !mPendingAttachments.isEmpty() ? accent : AcidTheme.searchBorder(mIsDarkMode);
        int iconCol = isWorking
            ? AcidTheme.iconDisabled(mIsDarkMode)
            : (!mPendingAttachments.isEmpty() ? accent : AcidTheme.muted(mIsDarkMode));
        mBtnAttachFiles.setBackground(AcidTheme.pillBg(ctx, bg, border, AcidTheme.RADIUS_PILL));
        mIconAttachFiles.setColor(iconCol);
        mBtnAttachFiles.setAlpha(isWorking ? 0.5f : 1.0f);
    }

    private void renderPendingAttachmentsBar() {
        updateAttachButtonAppearance();
        updateSendStopButtonState();
        if (mPendingAttachmentsScroll == null || mPendingAttachmentsRow == null) return;
        mPendingAttachmentsRow.removeAllViews();
        if (mPendingAttachments.isEmpty() && !mIsImportingAttachments) {
            mPendingAttachmentsScroll.setVisibility(View.GONE);
            return;
        }
        Context ctx = getContext();
        mPendingAttachmentsScroll.setBackgroundColor(AcidTheme.sheetBg(mIsDarkMode));
        mPendingAttachmentsScroll.setMinimumHeight(AcidTheme.dp(ctx, 44));
        mPendingAttachmentsScroll.setVisibility(View.VISIBLE);

        final File wsDir = mAgentLoop != null ? mAgentLoop.getWorkspaceDir() : null;
        int cardBg = AcidTheme.subtle(mIsDarkMode);
        int cardBorder = AcidTheme.subtleBorder(mIsDarkMode);
        int textCol = AcidTheme.text(mIsDarkMode);
        int mutedCol = AcidTheme.muted(mIsDarkMode);
        int accentCol = AcidTheme.accent(mIsDarkMode);

        for (int i = 0; i < mPendingAttachments.size(); i++) {
            final AgentAttachmentHelper.AttachmentItem att = mPendingAttachments.get(i);
            final int index = i;

            LinearLayout chip = new LinearLayout(ctx);
            chip.setOrientation(LinearLayout.HORIZONTAL);
            chip.setGravity(Gravity.CENTER_VERTICAL);
            chip.setBackground(AcidTheme.cardBorderBg(ctx, cardBg, cardBorder, 1, AcidTheme.RADIUS_CONTROL));
            chip.setPadding(AcidTheme.dp(ctx, 6), AcidTheme.dp(ctx, 4), AcidTheme.dp(ctx, 6), AcidTheme.dp(ctx, 4));

            if (att.isImage && wsDir != null && !att.relativePath.isEmpty()) {
                Bitmap thumb = loadCachedThumb(new File(wsDir, att.relativePath), AcidTheme.dp(ctx, 30));
                if (thumb != null) {
                    ImageView iv = new ImageView(ctx);
                    iv.setImageBitmap(thumb);
                    iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
                    LinearLayout.LayoutParams ivLp = new LinearLayout.LayoutParams(AcidTheme.dp(ctx, 28), AcidTheme.dp(ctx, 28));
                    ivLp.rightMargin = AcidTheme.dp(ctx, 6);
                    chip.addView(iv, ivLp);
                } else {
                    AcidIcons.SvgIconView ic = new AcidIcons.SvgIconView(ctx, AcidIcons.ICON_FILE_IMAGE, accentCol, 18);
                    LinearLayout.LayoutParams icLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                    icLp.rightMargin = AcidTheme.dp(ctx, 5);
                    chip.addView(ic, icLp);
                }
            } else {
                int iconId = AgentAttachmentHelper.resolveIconForAttachment(att);
                AcidIcons.SvgIconView ic = new AcidIcons.SvgIconView(ctx, iconId, accentCol, 18);
                LinearLayout.LayoutParams icLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                icLp.rightMargin = AcidTheme.dp(ctx, 5);
                chip.addView(ic, icLp);
            }

            LinearLayout infoCol = new LinearLayout(ctx);
            infoCol.setOrientation(LinearLayout.VERTICAL);
            TextView tvName = new TextView(ctx);
            tvName.setText(att.displayName);
            tvName.setTextColor(textCol);
            tvName.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_BADGE);
            tvName.setTypeface(Typeface.DEFAULT_BOLD);
            tvName.setSingleLine(true);
            tvName.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            tvName.setMaxWidth(AcidTheme.dp(ctx, 118));
            infoCol.addView(tvName);

            TextView tvSize = new TextView(ctx);
            tvSize.setText(AgentAttachmentHelper.formatFileSize(att.sizeBytes));
            tvSize.setTextColor(mutedCol);
            tvSize.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_BADGE);
            infoCol.addView(tvSize);
            chip.addView(infoCol);

            LinearLayout btnRemove = new LinearLayout(ctx);
            btnRemove.setGravity(Gravity.CENTER);
            int rmPad = AcidTheme.dp(ctx, 5);
            btnRemove.setPadding(rmPad, rmPad, rmPad, rmPad);
            btnRemove.addView(new AcidIcons.SvgIconView(ctx, AcidIcons.ICON_CLOSE, mutedCol, 13));
            btnRemove.setOnClickListener(new OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (index >= 0 && index < mPendingAttachments.size()) {
                        AgentAttachmentHelper.AttachmentItem removed = mPendingAttachments.remove(index);
                        AgentAttachmentHelper.deletePendingUploadIfSafe(wsDir, removed);
                        renderPendingAttachmentsBar();
                    }
                }
            });
            chip.addView(btnRemove);

            LinearLayout.LayoutParams chipLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            );
            chipLp.rightMargin = AcidTheme.dp(ctx, 6);
            mPendingAttachmentsRow.addView(chip, chipLp);
        }

        if (mIsImportingAttachments) {
            TextView tvImporting = new TextView(ctx);
            tvImporting.setText(AcidLocale.tr("正在读取附件..."));
            tvImporting.setTextColor(mutedCol);
            tvImporting.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_BADGE);
            tvImporting.setPadding(AcidTheme.dp(ctx, 8), AcidTheme.dp(ctx, 4), AcidTheme.dp(ctx, 8), AcidTheme.dp(ctx, 4));
            mPendingAttachmentsRow.addView(tvImporting);
        }
        mPendingAttachmentsRow.requestLayout();
        mPendingAttachmentsScroll.requestLayout();
        if (mDrawerPanel != null) {
            mDrawerPanel.requestLayout();
        }
    }

    private boolean hasPendingTextOrAttachments() {
        String text = mEtAgentTaskInput != null ? mEtAgentTaskInput.getText().toString().trim() : "";
        return !text.isEmpty() || !mPendingAttachments.isEmpty();
    }

    private void updateSendStopButtonState() {
        if (mBtnAgentSendStop == null) return;
        boolean running = mAgentLoop != null && mAgentLoop.isRunning();
        boolean paused = mAgentLoop != null && mAgentLoop.isPausedForTakeover();
        int mode = resolveSendStopButtonMode(running, paused, hasPendingTextOrAttachments());
        int accent = AcidTheme.accent(mIsDarkMode);
        if (mode == BTN_MODE_STOP) {
            mBtnAgentSendStop.update(AcidIcons.ICON_CLOSE, "停止", AcidTheme.COLOR_RED);
        } else if (mode == BTN_MODE_RESUME) {
            mBtnAgentSendStop.update(AcidIcons.ICON_AGENT, "继续", accent);
        } else {
            mBtnAgentSendStop.update(AcidIcons.ICON_SEND, "发送", accent);
        }
    }

    public void triggerAgentSubmitOrStop() {
        if (mAgentLoop == null) return;
        String task = mEtAgentTaskInput != null ? mEtAgentTaskInput.getText().toString().trim() : "";
        boolean hasInput = !task.isEmpty() || !mPendingAttachments.isEmpty();

        if (mAgentLoop.isRunning()) {
            if (!hasInput) {
                mAgentLoop.stopLoop();
                setHasUnread(false);
                AcidFeedback.info(getContext(), "已停止当前 Agent 任务");
                return;
            }
            if (mIsImportingAttachments) {
                AcidFeedback.info(getContext(), "正在导入所选附件，请稍候...");
                return;
            }
            List<AgentAttachmentHelper.AttachmentItem> toSend =
                new ArrayList<AgentAttachmentHelper.AttachmentItem>(mPendingAttachments);
            mPendingAttachments.clear();
            renderPendingAttachmentsBar();
            mEtAgentTaskInput.setText("");
            setHasUnread(false);
            hideKeyboard();
            mAgentLoop.steerOrSubmitUserTask(task, toSend);
            return;
        }
        if (mAgentLoop.isPausedForTakeover()) {
            if (!hasInput) {
                setHasUnread(false);
                hideKeyboard();
                mAgentLoop.resumeFromTakeover();
                return;
            }
            if (mIsImportingAttachments) {
                AcidFeedback.info(getContext(), "正在导入所选附件，请稍候...");
                return;
            }
            List<AgentAttachmentHelper.AttachmentItem> toSend =
                new ArrayList<AgentAttachmentHelper.AttachmentItem>(mPendingAttachments);
            mPendingAttachments.clear();
            renderPendingAttachmentsBar();
            mEtAgentTaskInput.setText("");
            setHasUnread(false);
            hideKeyboard();
            mAgentLoop.resumeFromTakeover(task, toSend);
            return;
        }
        if (mIsImportingAttachments) {
            AcidFeedback.info(getContext(), "正在导入所选附件，请稍候...");
            return;
        }
        if (!hasInput) {
            AcidFeedback.warn(getContext(), "请输入要让 Agent 执行的任务指令，或点击左侧 + 上传附件");
            return;
        }
        List<AgentAttachmentHelper.AttachmentItem> toSend = new ArrayList<AgentAttachmentHelper.AttachmentItem>(mPendingAttachments);
        mPendingAttachments.clear();
        renderPendingAttachmentsBar();
        mEtAgentTaskInput.setText("");
        setHasUnread(false);
        hideKeyboard();
        mAgentLoop.submitUserTask(task, toSend);
    }

    public void refreshAgentStatusLabel() {
        if (mTvAgentLoopStatus != null && mAgentLoop != null && !mAgentLoop.isRunning() && !mAgentLoop.isPausedForTakeover()) {
            mTvAgentLoopStatus.setText(AcidLocale.tr(mAgentLoop.getModelStatusDisplay()));
        }
    }

    public void applyTheme(boolean isDark) {
        mIsDarkMode = isDark;
        Context ctx = getContext();
        int text = AcidTheme.text(isDark);
        int muted = AcidTheme.muted(isDark);
        int searchBg = AcidTheme.searchBg(isDark);
        int searchBorder = AcidTheme.searchBorder(isDark);

        if (mDrawerPanel != null) {
            int floatBg = AcidTheme.panelBg(isDark);
            int floatBorder = AcidTheme.panelBorder(isDark);
            mDrawerPanel.setBackground(AcidTheme.cardBorderBg(ctx, floatBg, floatBorder, 2, AcidTheme.RADIUS_SHEET));
        }
        if (mAgentHeaderBar != null) {
            GradientDrawable headGd = new GradientDrawable();
            headGd.setColor(AcidTheme.sheetBg(isDark));
            float hr = AcidTheme.dp(ctx, AcidTheme.RADIUS_CARD);
            headGd.setCornerRadii(new float[]{hr, hr, hr, hr, 0, 0, 0, 0});
            mAgentHeaderBar.setBackground(headGd);
        }
        if (mHeaderDivider != null) mHeaderDivider.setBackgroundColor(AcidTheme.border(isDark));
        if (mInputDivider != null) mInputDivider.setBackgroundColor(AcidTheme.border(isDark));
        if (mIconModelConfig != null) mIconModelConfig.setColor(muted);
        if (mIconCloseDrawer != null) mIconCloseDrawer.setColor(muted);
        if (mTvAgentSessionTitle != null) {
            mTvAgentSessionTitle.setTextColor(text);
        }
        if (mAgentInputBar != null) {
            GradientDrawable inGd = new GradientDrawable();
            inGd.setColor(AcidTheme.sheetBg(isDark));
            float ir = AcidTheme.dp(ctx, AcidTheme.RADIUS_CARD);
            inGd.setCornerRadii(new float[]{0, 0, 0, 0, ir, ir, ir, ir});
            mAgentInputBar.setBackground(inGd);
        }
        if (mEtAgentTaskInput != null) {
            mEtAgentTaskInput.setBackground(AcidTheme.pillBg(ctx, searchBg, searchBorder, AcidTheme.RADIUS_PILL));
            mEtAgentTaskInput.setTextColor(text);
            mEtAgentTaskInput.setHintTextColor(muted);
        }
        renderPendingAttachmentsBar();
        if (mAgentLoop != null && mAgentLoop.getActiveSession() != null) {
            renderSessionChatStream(mAgentLoop.getActiveSession());
        }
    }

    private void hideKeyboard() {
        AcidTheme.hideKeyboard(this);
    }
}
