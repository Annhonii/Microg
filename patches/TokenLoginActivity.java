/*
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.auth.login;

import android.accounts.Account;
import android.accounts.AccountManager;
import android.app.KeyguardManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.os.PersistableBundle;
import android.text.InputType;
import android.text.format.DateUtils;
import android.util.Log;
import android.view.View;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.fragment.app.Fragment;
import androidx.preference.Preference;
import androidx.preference.PreferenceCategory;
import androidx.preference.PreferenceFragmentCompat;
import androidx.preference.PreferenceScreen;
import androidx.preference.PreferenceViewHolder;

import com.google.android.gms.R;
import com.google.android.material.appbar.CollapsingToolbarLayout;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.textfield.TextInputEditText;
import com.google.android.material.textfield.TextInputLayout;

import org.microg.gms.auth.AuthConstants;
import org.microg.gms.auth.AuthManager;
import org.microg.gms.auth.AuthRequest;
import org.microg.gms.auth.AuthResponse;
import org.microg.gms.checkin.CheckinManager;
import org.microg.gms.checkin.LastCheckinInfo;
import org.microg.gms.common.Constants;
import org.microg.gms.people.ContactSyncPreferences;
import org.microg.gms.people.PeopleManager;
import org.microg.gms.people.sync.SyncMode;

import static android.accounts.AccountManager.PACKAGE_NAME_KEY_LEGACY_NOT_VISIBLE;
import static android.accounts.AccountManager.VISIBILITY_USER_MANAGED_VISIBLE;
import static org.microg.gms.auth.AuthPrefs.isAuthVisible;
import static org.microg.gms.gcm.ExtensionsKt.ACTION_GCM_REGISTER_ACCOUNT;
import static org.microg.gms.gcm.ExtensionsKt.KEY_GCM_REGISTER_ACCOUNT_NAME;

/**
 * Add an account from a master token (aas_et/...), and export the token of an existing account.
 * Must stay android:exported="false".
 */
public class TokenLoginActivity extends AppCompatActivity {
    private static final String TAG = "GmsTokenLogin";
    private static final int REQUEST_UNLOCK = 1;
    private static final int REQUEST_CONTACTS = 2;
    static final String EXTRA_SETUP_CONTACTS = "setup_contacts";

    private Account pendingExport;
    private boolean setupOnly;
    private boolean loggingIn;
    private Object syncListener;

    /** A row with a "Copy token" button on the side, once an account exists. */
    private static class CopyTokenPreference extends Preference {
        private final Runnable copy;

        CopyTokenPreference(Context context, Runnable copy) {
            super(context);
            this.copy = copy;
            if (copy != null) setWidgetLayoutResource(R.layout.pref_copy_token);
        }

        @Override
        public void onBindViewHolder(@NonNull PreferenceViewHolder holder) {
            super.onBindViewHolder(holder);
            View button = holder.findViewById(R.id.copy_token);
            if (button != null) button.setOnClickListener(v -> copy.run());
        }
    }

    /** Same look as the other microG settings screens. */
    public static class ScreenFragment extends PreferenceFragmentCompat {
        @Override
        public void onCreatePreferences(Bundle savedInstanceState, String rootKey) {
            setPreferenceScreen(getPreferenceManager().createPreferenceScreen(requireContext()));
        }

        @Override
        public void onResume() {
            super.onResume();
            refresh();
        }

        void refresh() {
            TokenLoginActivity activity = (TokenLoginActivity) getActivity();
            PreferenceScreen screen = getPreferenceScreen();
            if (activity == null || screen == null) return;
            screen.removeAll();
            Account[] accounts = AccountManager.get(activity).getAccountsByType(AuthConstants.DEFAULT_ACCOUNT_TYPE);

            PreferenceCategory add = category(screen, "Sign in");
            row(add, "Sign in manually", "Use your email and password",
                    () -> startActivity(new Intent(activity, LoginActivity.class)));
            CopyTokenPreference withToken = new CopyTokenPreference(add.getContext(),
                    accounts.length == 0 ? null : () -> activity.chooseExport(accounts));
            withToken.setTitle("Sign in with token");
            withToken.setSummary("Use your email and master token");
            withToken.setIconSpaceReserved(false);
            withToken.setOnPreferenceClickListener(p -> {
                activity.showLoginDialog();
                return true;
            });
            add.addPreference(withToken);

            if (accounts.length == 0) return;
            PreferenceCategory sync = category(screen, "Contacts sync");
            row(sync, "Sync contacts now", "Also runs automatically", activity::syncContacts);
            for (Account account : accounts) {
                row(sync, account.name, activity.statusText(account), null);
            }
        }

        private PreferenceCategory category(PreferenceScreen screen, String title) {
            PreferenceCategory category = new PreferenceCategory(screen.getContext());
            category.setTitle(title);
            category.setIconSpaceReserved(false);
            screen.addPreference(category);
            return category;
        }

        private void row(PreferenceCategory category, String title, String summary, Runnable action) {
            Preference preference = new Preference(category.getContext());
            preference.setTitle(title);
            preference.setSummary(summary);
            preference.setIconSpaceReserved(false);
            preference.setSelectable(action != null);
            if (action != null) preference.setOnPreferenceClickListener(p -> {
                action.run();
                return true;
            });
            category.addPreference(preference);
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        setContentView(R.layout.activity_token_login);
        setSupportActionBar(findViewById(R.id.toolbar));
        getSupportActionBar().setDisplayHomeAsUpEnabled(true);
        CollapsingToolbarLayout header = findViewById(R.id.collapsing_toolbar);
        header.setTitle("Add Google account");
        if (savedInstanceState == null) {
            getSupportFragmentManager().beginTransaction()
                    .replace(R.id.token_login_content, new ScreenFragment())
                    .commit();
        }
        if (getIntent().getBooleanExtra(EXTRA_SETUP_CONTACTS, false)) {
            setupOnly = true;
            if (savedInstanceState == null) syncContacts();
        }
    }

    @Override
    public boolean onSupportNavigateUp() {
        finish();
        return true;
    }

    @Override
    protected void onResume() {
        super.onResume();
        syncListener = ContentResolver.addStatusChangeListener(
                ContentResolver.SYNC_OBSERVER_TYPE_ACTIVE, which -> runOnUiThread(this::refreshScreen));
    }

    @Override
    protected void onPause() {
        if (syncListener != null) ContentResolver.removeStatusChangeListener(syncListener);
        syncListener = null;
        super.onPause();
    }

    private void refreshScreen() {
        Fragment fragment = getSupportFragmentManager().findFragmentById(R.id.token_login_content);
        if (fragment instanceof ScreenFragment && fragment.isResumed()) ((ScreenFragment) fragment).refresh();
    }

    private void chooseExport(Account[] accounts) {
        if (accounts.length == 1) {
            confirmUnlock(accounts[0]);
            return;
        }
        String[] names = new String[accounts.length];
        for (int i = 0; i < accounts.length; i++) names[i] = accounts[i].name;
        new MaterialAlertDialogBuilder(this)
                .setTitle("Copy token of")
                .setItems(names, (dialog, which) -> confirmUnlock(accounts[which]))
                .show();
    }

    private String statusText(Account account) {
        ContactSyncPreferences prefs = new ContactSyncPreferences(this, account);
        if (ContentResolver.isSyncActive(account, ContactSyncPreferences.AUTHORITY)) return "Syncing...";
        String status = prefs.getStatus();
        if (status.isEmpty()) return "Not synced yet";
        if (status.equals("success")) {
            return "Up to date, " + DateUtils.getRelativeTimeSpanString(prefs.getLastSuccess());
        }
        return "Problem: " + status + " " + prefs.getDiagnostic();
    }

    private void toast(String text) {
        Toast.makeText(this, text, Toast.LENGTH_LONG).show();
    }

    private void syncContacts() {
        if (Build.VERSION.SDK_INT >= 23 && checkSelfPermission(android.Manifest.permission.WRITE_CONTACTS)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{android.Manifest.permission.READ_CONTACTS,
                    android.Manifest.permission.WRITE_CONTACTS}, REQUEST_CONTACTS);
            return;
        }
        for (Account account : AccountManager.get(this).getAccountsByType(AuthConstants.DEFAULT_ACCOUNT_TYPE)) {
            new ContactSyncPreferences(this, account).configure(SyncMode.TWO_WAY, 0L, null, true);
        }
        toast("Contacts sync started");
        if (setupOnly) finish();
        else refreshScreen();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions, @NonNull int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode == REQUEST_CONTACTS && results.length > 0
                && results[0] == android.content.pm.PackageManager.PERMISSION_GRANTED) syncContacts();
        else if (setupOnly) finish();
    }

    private TextInputLayout field(Context context, LinearLayout parent, String hint, int inputType) {
        TextInputLayout layout = new TextInputLayout(context);
        layout.setHint(hint);
        TextInputEditText edit = new TextInputEditText(layout.getContext());
        edit.setInputType(inputType);
        if (Build.VERSION.SDK_INT >= 26) edit.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        layout.addView(edit);
        parent.addView(layout);
        return layout;
    }

    private void showLoginDialog() {
        if (loggingIn) return;
        MaterialAlertDialogBuilder builder = new MaterialAlertDialogBuilder(this);
        LinearLayout form = new LinearLayout(builder.getContext());
        form.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (24 * getResources().getDisplayMetrics().density);
        form.setPadding(pad, pad / 3, pad, 0);
        TextInputLayout email = field(builder.getContext(), form, "Email",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS);
        TextInputLayout token = field(builder.getContext(), form, "Master token (aas_et/...)",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        token.setEndIconMode(TextInputLayout.END_ICON_PASSWORD_TOGGLE);
        builder.setTitle("Add account with token")
                .setMessage("This token gives full access to your Google account. Never share it.")
                .setView(form)
                .setPositiveButton("Sign in", (dialog, which) -> startLogin(
                        String.valueOf(email.getEditText().getText()).trim(),
                        String.valueOf(token.getEditText().getText()).trim()))
                .setNegativeButton("Cancel", null)
                .show()
                .getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
    }

    private void startLogin(String name, String master) {
        if (!name.contains("@") || !master.startsWith("aas_et/")) {
            toast("Enter an email and a token starting with aas_et/");
            return;
        }
        Account account = new Account(name, AuthConstants.DEFAULT_ACCOUNT_TYPE);
        AccountManager accountManager = AccountManager.get(this);
        for (Account existing : accountManager.getAccountsByType(AuthConstants.DEFAULT_ACCOUNT_TYPE)) {
            if (existing.name.equalsIgnoreCase(name)) {
                toast("Account already added");
                return;
            }
        }
        loggingIn = true;
        toast("Signing in...");
        new Thread(() -> {
            String error = addAccount(accountManager, account, master);
            runOnUiThread(() -> {
                loggingIn = false;
                if (error == null) {
                    toast("Account added");
                    syncContacts();
                } else {
                    toast("Sign in failed: " + error);
                }
            });
        }).start();
    }

    /** Returns null on success. The token is checked with Google before anything is saved. */
    private String addAccount(AccountManager accountManager, Account account, String master) {
        try {
            if (LastCheckinInfo.read(this).getAndroidId() == 0) CheckinManager.checkin(this, false);
            AuthResponse response = new AuthRequest().fromContext(this)
                    .appIsGms()
                    .callerIsGms()
                    .service("ac2dm")
                    .email(account.name)
                    .token(master)
                    .systemPartition(true)
                    .hasPermission(true)
                    .addAccount()
                    .getAccountId()
                    .droidguardResults("null")
                    .getResponse();
            if (response.auth == null) return "token rejected";
            if (!accountManager.addAccountExplicitly(account, master, null)) return "could not create account";

            accountManager.setAuthToken(account, "SID", response.Sid);
            accountManager.setAuthToken(account, "LSID", response.LSid);
            accountManager.setUserData(account, "flags", "1");
            accountManager.setUserData(account, "services", response.services);
            accountManager.setUserData(account, "oauthAccessToken", "1");
            accountManager.setUserData(account, "firstName", response.firstName);
            accountManager.setUserData(account, "lastName", response.lastName);

            AuthManager authManager = new AuthManager(this, account.name, Constants.GMS_PACKAGE_NAME, "ac2dm");
            authManager.setPermitted(true);
            authManager.storeResponse(response);
            String accountId = PeopleManager.loadUserInfo(this, account);
            if (accountId != null && !accountId.isEmpty())
                accountManager.setUserData(account, "GoogleUserId", accountId);
            if (isAuthVisible(this) && Build.VERSION.SDK_INT >= 26) {
                accountManager.setAccountVisibility(account, PACKAGE_NAME_KEY_LEGACY_NOT_VISIBLE, VISIBILITY_USER_MANAGED_VISIBLE);
            }
        } catch (Exception e) {
            Log.w(TAG, "Token login failed", e);
            return String.valueOf(e.getMessage());
        }
        try {
            CheckinManager.checkin(this, true);
        } catch (Exception e) {
            Log.w(TAG, "Checkin failed", e);
        }
        Intent register = new Intent(ACTION_GCM_REGISTER_ACCOUNT);
        register.setPackage(Constants.GMS_PACKAGE_NAME);
        register.putExtra(KEY_GCM_REGISTER_ACCOUNT_NAME, account.name);
        sendBroadcast(register);
        return null;
    }

    @SuppressWarnings("deprecation")
    private void confirmUnlock(Account account) {
        KeyguardManager keyguard = (KeyguardManager) getSystemService(KEYGUARD_SERVICE);
        Intent intent = Build.VERSION.SDK_INT >= 23 && keyguard.isDeviceSecure()
                ? keyguard.createConfirmDeviceCredentialIntent("Export token", account.name) : null;
        if (intent == null) {
            toast("Set a screen lock first");
            return;
        }
        pendingExport = account;
        startActivityForResult(intent, REQUEST_UNLOCK);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQUEST_UNLOCK || resultCode != RESULT_OK || pendingExport == null) return;
        String master = AccountManager.get(this).getPassword(pendingExport);
        pendingExport = null;
        if (master == null) {
            toast("No token stored");
            return;
        }
        copy(master);
    }

    private void copy(String master) {
        ClipData clip = ClipData.newPlainText("token", master);
        if (Build.VERSION.SDK_INT >= 24) {
            PersistableBundle extras = new PersistableBundle();
            extras.putBoolean("android.content.extra.IS_SENSITIVE", true);
            clip.getDescription().setExtras(extras);
        }
        ((ClipboardManager) getSystemService(CLIPBOARD_SERVICE)).setPrimaryClip(clip);
        toast("Token copied. Never share it.");
    }
}
