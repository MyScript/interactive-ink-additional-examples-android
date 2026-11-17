package com.myscript.iink.samples.writetotype.utils;

import android.content.DialogInterface;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.fragment.app.DialogFragment;
import androidx.preference.PreferenceFragmentCompat;

import com.myscript.iink.samples.writetotype.R;

public class SettingsFragment extends PreferenceFragmentCompat {

    public static final String TAG = "SettingsFragment";

    @Override
    public void onCreatePreferences(@Nullable Bundle savedInstanceState, @Nullable String rootKey) {
        addPreferencesFromResource(R.xml.settings);
    }

    public static class Dialog extends DialogFragment {
        public interface OnDismissListener {
            void onDismiss();
        }

        private OnDismissListener mListener;

        public void setOnDismissListener(OnDismissListener listener) {
            mListener = listener;
        }

        @Override
        public View onCreateView(@Nullable LayoutInflater inflater, @Nullable ViewGroup container, @Nullable Bundle savedInstanceState) {
            return inflater.inflate(R.layout.fragment_settings, container, false);
        }

        @Override
        public void onDismiss(@NonNull DialogInterface dialog) {
            if (mListener != null) {
                mListener.onDismiss();
            }
            super.onDismiss(dialog);
        }
    }
}
