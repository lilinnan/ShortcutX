package com.lilinnan.shortcutx.ui;

import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.fragment.app.Fragment;

import com.lilinnan.shortcutx.MainActivity;

/**
 * Lightweight Fragment hosting one main tab page inside {@link androidx.viewpager2.widget.ViewPager2}.
 * Each tab keeps its own independent scroll container so horizontal swiping feels fluid and preserves
 * scroll position across pages.
 */
public class TabPageFragment extends Fragment {

    private static final String ARG_TAB_INDEX = "tab_index";

    private int mTabIndex = 0;
    private ScrollView mScrollView;
    private LinearLayout mContentContainer;
    private int mPendingTopPad = -1;
    private int mPendingBottomPad = -1;

    public static TabPageFragment newInstance(int tabIndex) {
        TabPageFragment f = new TabPageFragment();
        Bundle args = new Bundle();
        args.putInt(ARG_TAB_INDEX, tabIndex);
        f.setArguments(args);
        return f;
    }

    @Override
    public void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (getArguments() != null) {
            mTabIndex = getArguments().getInt(ARG_TAB_INDEX, 0);
        }
    }

    @Nullable
    @Override
    public View onCreateView(
            @NonNull LayoutInflater inflater,
            @Nullable ViewGroup container,
            @Nullable Bundle savedInstanceState
    ) {
        android.content.Context ctx = requireContext();
        mScrollView = new ScrollView(ctx);
        mScrollView.setClipToPadding(false);
        mScrollView.setVerticalScrollBarEnabled(false);

        mContentContainer = new LinearLayout(ctx);
        mContentContainer.setOrientation(LinearLayout.VERTICAL);

        int hPad = UiKit.dp(ctx, 14);
        int topPad = mPendingTopPad >= 0 ? mPendingTopPad : UiKit.dp(ctx, 96);
        int bottomPad = mPendingBottomPad >= 0 ? mPendingBottomPad : UiKit.dp(ctx, 114);
        mContentContainer.setPadding(hPad, topPad, hPad, bottomPad);

        mScrollView.addView(mContentContainer, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        ));

        refreshContent();
        return mScrollView;
    }

    public int getTabIndex() {
        return mTabIndex;
    }

    public void applyInsetsPadding(int topPadPx, int bottomPadPx) {
        mPendingTopPad = topPadPx;
        mPendingBottomPad = bottomPadPx;
        if (mContentContainer != null && getContext() != null) {
            int hPad = UiKit.dp(getContext(), 14);
            mContentContainer.setPadding(hPad, topPadPx, hPad, bottomPadPx);
        }
    }

    public void refreshContent() {
        if (mContentContainer == null) return;
        if (!(getActivity() instanceof MainActivity)) return;
        MainActivity activity = (MainActivity) getActivity();
        mContentContainer.removeAllViews();
        activity.renderTabInto(mTabIndex, mContentContainer);
    }

    public void scrollToTop() {
        if (mScrollView != null) {
            mScrollView.scrollTo(0, 0);
        }
    }
}
