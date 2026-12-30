package com.fongmi.aiagent;

import android.content.Context;
import android.security.keystore.*;
import java.io.*;
import java.security.KeyStore;
import javax.crypto.*;
import javax.crypto.spec.GCMParameterSpec;

record Settings(String url, String model, String token) {
    private static final String NAME = "ai_agent_model";

    private static SecretKey key() throws Exception {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        if (store.containsAlias(NAME)) return (SecretKey) store.getKey(NAME, null);
        KeyGenerator generator = KeyGenerator.getInstance("AES", "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(NAME, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes("GCM").setEncryptionPaddings("NoPadding").build());
        return generator.generateKey();
    }

    static File file(Context context) { return new File(context.getNoBackupFilesDir(), NAME); }

    void save(Context context) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key());
        try (DataOutputStream out = new DataOutputStream(new FileOutputStream(file(context)))) {
            out.write(cipher.getIV());
            out.write(cipher.doFinal((url+"\n"+model+"\n"+token).getBytes("UTF-8")));
        }
    }

    static Settings read(Context context) {
        if (!file(context).exists()) return null;
        try (DataInputStream in = new DataInputStream(new FileInputStream(file(context)))) {
            byte[] iv = new byte[12];
            in.readFully(iv);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(128, iv));
            byte[] bytes = new byte[in.available()];
            in.readFully(bytes);
            String[] fields = new String(cipher.doFinal(bytes), "UTF-8").split("\n");
            return new Settings(fields[0], fields[1], fields[2]);
        } catch (Exception e) { return null; }
    }
}
