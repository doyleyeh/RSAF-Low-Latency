// SPDX-License-Identifier: MIT
package dev.yeh.rsaf.probe;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.net.Uri;
import android.provider.DocumentsContract;

public class ChooseTree extends Activity {
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        if (state == null) {
            Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
            String initial = getIntent().getStringExtra("initial_document_uri");
            if (initial != null) picker.putExtra(DocumentsContract.EXTRA_INITIAL_URI, Uri.parse(initial));
            startActivityForResult(picker, 1);
        }
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (result == RESULT_OK && data != null && data.getData() != null) {
            int flags = data.getFlags() & (Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            getContentResolver().takePersistableUriPermission(data.getData(), flags);
            getSharedPreferences("probe", MODE_PRIVATE).edit().remove("directoryId").putString("tree", data.getData().toString()).commit();
        }
        finish();
    }
}
