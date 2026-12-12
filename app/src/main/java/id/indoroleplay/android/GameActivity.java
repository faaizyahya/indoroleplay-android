package id.indoroleplay.android;

import android.graphics.Color;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.view.Gravity;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import host.runtimebridge.RuntimeSession;
import host.runtimebridge.SurfaceHandle;
import host.androidsurface.SurfaceTeardownController;

import java.lang.ref.WeakReference;

import com.nvidia.devtech.NvEventQueueActivity;

/** Native-surface shell. Gameplay remains gated until authorized runtime and verified data exist. */
public final class GameActivity extends NvEventQueueActivity implements SurfaceHolder.Callback {
    private static final int REQUEST_RUNTIME_DATA_TREE = 4102;
    private IndoRoleplayApplication app;
    private SurfaceHandle surfaceHandle;
    private RuntimeSession session;
    private TextView status;
    private Button importData;
    private Button cancelImport;
    private SurfaceView gameplaySurface;
    private int surfaceWidth;
    private int surfaceHeight;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        app = (IndoRoleplayApplication) getApplication();
        app.bindNativeRuntimeHost(this);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);

        FrameLayout root = new FrameLayout(this);
        SurfaceView surface = new SurfaceView(this);
        gameplaySurface = surface;
        surface.setBackgroundColor(Color.BLACK);
        surface.getHolder().addCallback(this);
        surface.setOnTouchListener((view, event) -> dispatchRuntimeTouch(event));
        root.addView(surface, new FrameLayout.LayoutParams(-1, -1));

        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setGravity(Gravity.CENTER);
        panel.setPadding(32, 24, 32, 24);
        panel.setBackgroundColor(0xCC101820);
        FrameLayout.LayoutParams panelParams = new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER);
        root.addView(panel, panelParams);

        TextView title = new TextView(this);
        title.setText("INDOROLEPLAY");
        title.setTextColor(Color.WHITE);
        title.setTextSize(24);
        title.setGravity(Gravity.CENTER);
        panel.addView(title);

        status = new TextView(this);
        status.setTextColor(0xFFD7E2EA);
        status.setGravity(Gravity.CENTER);
        status.setText("Native runtime unavailable\nGame data is not configured");
        panel.addView(status);

        Button play = new Button(this);
        play.setText("PLAY");
        play.setEnabled(false);
        play.setContentDescription("Play is unavailable until an authorized native runtime and verified game data are available");
        panel.addView(play);

        importData = new Button(this);
        importData.setText("IMPORT GTA SA 2.10 FILES");
        importData.setOnClickListener(view -> chooseRuntimeDataFolder());
        panel.addView(importData);
        cancelImport = new Button(this);
        cancelImport.setText("CANCEL IMPORT");
        cancelImport.setVisibility(View.GONE);
        cancelImport.setOnClickListener(view -> app.gameData().cancelImport());
        panel.addView(cancelImport);
        setContentView(root);
        refreshStatus();
    }

    @Override public void surfaceCreated(SurfaceHolder holder) {
        if (surfaceHandle != null) {
            requestTeardown(surfaceHandle);
            surfaceHandle = null;
        }
        try {
            surfaceHandle = app.surfaces().attach(holder.getSurface());
            refreshStatus();
        } catch (IllegalArgumentException invalid) {
            surfaceHandle = null;
            status.setText("Display surface is unavailable");
        }
    }

    @Override public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        if ((surfaceWidth != 0 || surfaceHeight != 0)
                && (surfaceWidth != width || surfaceHeight != height)) {
            // Runtime Bridge has no resize/rebind command. Retire the old identity, wait for
            // native cleanup, then publish a new surface generation over the resized Surface.
            SurfaceHandle oldSurface = surfaceHandle;
            requestTeardown(oldSurface);
            try {
                surfaceHandle = app.surfaces().attach(holder.getSurface());
            } catch (IllegalArgumentException invalid) {
                surfaceHandle = null;
                status.setText("Display surface is unavailable after resize");
            }
        }
        surfaceWidth = width;
        surfaceHeight = height;
        refreshStatus();
    }

    @Override public void surfaceDestroyed(SurfaceHolder holder) {
        retireCurrentSurface();
        requestTeardown(surfaceHandle);
        surfaceHandle = null;
    }

    @Override protected void onPause() {
        requestTeardown(null);
        super.onPause();
    }

    @Override protected void onResume() {
        super.onResume();
        refreshStatus();
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQUEST_RUNTIME_DATA_TREE) return;
        if (resultCode != RESULT_OK || data == null || data.getData() == null) {
            refreshStatus();
            return;
        }
        Uri tree = data.getData();
        WeakReference<GameActivity> reference = new WeakReference<>(this);
        if (!app.gameData().importFromTree(tree, (state, percent, message) -> {
            GameActivity target = reference.get();
            if (target == null || target.isFinishing() || target.status == null) return;
            String dataReady = target.app.gameData().isReady()
                    ? "Validated data: READY (active generation)"
                    : "Validated data: NOT READY";
            target.status.setText(state + " · " + percent + "%\n" + dataReady + "\n" + message);
            boolean busy = state == GameDataManager.State.IMPORTING || state == GameDataManager.State.VALIDATING;
            target.importData.setEnabled(!busy);
            target.cancelImport.setVisibility(busy ? View.VISIBLE : View.GONE);
        })) {
            status.setText("An import is already in progress");
        }
    }

    @Override protected void onDestroy() {
        requestTeardown(surfaceHandle);
        surfaceHandle = null;
        super.onDestroy();
    }

    private void requestTeardown(SurfaceHandle retiringSurface) {
        RuntimeSession current = session;
        SurfaceTeardownController.Operation operation = app.requestRuntimeTeardown(retiringSurface, current);
        if (operation.state() == SurfaceTeardownController.State.STOP_REQUESTED
                || operation.state() == SurfaceTeardownController.State.CLEANUP_PENDING) {
            status.setText("Runtime cleanup pending");
        }
        WeakReference<GameActivity> activity = new WeakReference<>(this);
        operation.outcome().whenComplete((outcome, failure) -> {
            GameActivity target = activity.get();
            if (target == null) return;
            target.runOnUiThread(() -> {
                if (target.session == current) target.session = null;
                if (!target.isFinishing() && target.status != null && outcome != null
                        && outcome != SurfaceTeardownController.State.RELEASED)
                    target.status.setText("Runtime cleanup " + outcome.name().toLowerCase(java.util.Locale.ROOT));
            });
        });
    }

    private void refreshStatus() {
        if (status == null) return;
        String surface = surfaceHandle == null ? "Surface pending" : "Surface ready";
        String runtime = app.runtimeAvailable() ? "Native runtime detected; authorization/data gate remains closed"
                : "Native runtime unavailable";
        GameDataManager.State dataState = app.gameData().state();
        String dataReady = app.gameData().isReady() ? "Validated data: READY" : "Validated data: NOT READY";
        status.setText(surface + "\n" + runtime + "\n" + dataReady + " · " + dataState
                + " — " + app.gameData().message());
        if (importData != null) {
            boolean busy = dataState == GameDataManager.State.IMPORTING || dataState == GameDataManager.State.VALIDATING;
            importData.setEnabled(!busy);
            cancelImport.setVisibility(busy ? View.VISIBLE : View.GONE);
        }
    }

    private void chooseRuntimeDataFolder() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
        startActivityForResult(intent, REQUEST_RUNTIME_DATA_TREE);
    }

    @Override protected android.view.Surface surfaceForRuntime() {
        return gameplaySurface == null ? null : gameplaySurface.getHolder().getSurface();
    }

    @Override protected int surfaceWidthForRuntime() { return surfaceWidth; }
    @Override protected int surfaceHeightForRuntime() { return surfaceHeight; }
}
