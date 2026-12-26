/*
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.auth.login;

import android.accounts.Account;
import android.accounts.AccountManager;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.KeyguardManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.os.PersistableBundle;
import android.text.InputType;
import android.util.Log;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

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
public class TokenLoginActivity extends Activity {
    private static final String TAG = "GmsTokenLogin";
    private static final int REQUEST_UNLOCK = 1;
    private static final int REQUEST_CONTACTS = 2;

    private EditText email;
    private EditText token;
    private Button login;
    private Account pendingExport;
    private TextView status;
    private boolean setupOnly;
    static final String EXTRA_SETUP_CONTACTS = "setup_contacts";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        setTitle("Token login");
        if (getIntent().getBooleanExtra(EXTRA_SETUP_CONTACTS, false)) {
            setupOnly = true;
            status = new TextView(this);
            setContentView(status);
            if (savedInstanceState == null) syncContacts();
            return;
        }

        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (20 * getResources().getDisplayMetrics().density);
        layout.setPadding(pad, pad, pad, pad);

        email = new EditText(this);
        email.setHint("Email");
        email.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS);
        layout.addView(email);

        token = new EditText(this);
        token.setHint("Master token (aas_et/...)");
        token.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        if (Build.VERSION.SDK_INT >= 26) token.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        layout.addView(token);

        login = new Button(this);
        login.setText("Login");
        login.setOnClickListener(v -> startLogin());
        layout.addView(login);

        TextView warning = new TextView(this);
        warning.setText("\nThis token gives full access to your Google account. Never share it.\n");
        layout.addView(warning);

        for (Account account : AccountManager.get(this).getAccountsByType(AuthConstants.DEFAULT_ACCOUNT_TYPE)) {
            Button export = new Button(this);
            export.setAllCaps(false);
            export.setText("Export token: " + account.name);
            export.setOnClickListener(v -> confirmUnlock(account));
            layout.addView(export);
        }

        Button contacts = new Button(this);
        contacts.setText("Sync contacts now");
        contacts.setOnClickListener(v -> syncContacts());
        layout.addView(contacts);

        status = new TextView(this);
        layout.addView(status);

        ScrollView scroll = new ScrollView(this);
        scroll.setFitsSystemWindows(true);
        scroll.addView(layout);
        setContentView(scroll);
    }

    @Override
    protected void onResume() {
        super.onResume();
        showStatus();
    }

    private void showStatus() {
        StringBuilder text = new StringBuilder();
        for (Account account : AccountManager.get(this).getAccountsByType(AuthConstants.DEFAULT_ACCOUNT_TYPE)) {
            ContactSyncPreferences prefs = new ContactSyncPreferences(this, account);
            text.append(account.name).append(": ").append(prefs.getStatus().isEmpty() ? "not synced yet" : prefs.getStatus())
                    .append(' ').append(prefs.getDiagnostic()).append('\n');
        }
        status.setText(text);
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
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        if (requestCode == REQUEST_CONTACTS && results.length > 0
                && results[0] == android.content.pm.PackageManager.PERMISSION_GRANTED) syncContacts();
        else if (setupOnly) finish();
    }

    private void toast(String text) {
        Toast.makeText(this, text, Toast.LENGTH_LONG).show();
    }

    private void startLogin() {
        String name = email.getText().toString().trim();
        String master = token.getText().toString().trim();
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
        login.setEnabled(false);
        toast("Logging in...");
        new Thread(() -> {
            String error = addAccount(accountManager, account, master);
            runOnUiThread(() -> {
                if (error == null) {
                    toast("Account added");
                    setupOnly = true;
                    syncContacts();
                } else {
                    login.setEnabled(true);
                    toast("Login failed: " + error);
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
        new AlertDialog.Builder(this)
                .setTitle("Master token")
                .setMessage(master)
                .setPositiveButton("Copy", (dialog, which) -> copy(master))
                .setNegativeButton("Close", null)
                .show()
                .getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
    }

    private void copy(String master) {
        ClipData clip = ClipData.newPlainText("token", master);
        if (Build.VERSION.SDK_INT >= 24) {
            PersistableBundle extras = new PersistableBundle();
            extras.putBoolean("android.content.extra.IS_SENSITIVE", true);
            clip.getDescription().setExtras(extras);
        }
        ((ClipboardManager) getSystemService(CLIPBOARD_SERVICE)).setPrimaryClip(clip);
        toast("Copied");
    }
}
