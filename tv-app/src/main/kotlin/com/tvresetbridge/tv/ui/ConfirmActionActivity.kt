package com.tvresetbridge.tv.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import com.tvresetbridge.core.json.BridgeJsonCodec
import com.tvresetbridge.core.model.ResetMethodType
import com.tvresetbridge.tv.R
import com.tvresetbridge.tv.bridge.TvBridgeRuntime
import com.tvresetbridge.tv.system.TvActionExecutor

class ConfirmActionActivity : Activity() {

    companion object {
        const val EXTRA_ACTION_TYPE = "extra_action_type"
        const val EXTRA_RESET_METHOD = "extra_reset_method"
        const val EXTRA_REQUESTED_BY = "extra_requested_by"

        const val TYPE_FACTORY_RESET = "FACTORY_RESET"
        const val TYPE_CLEAN_CACHE = "CLEAN_CACHE"
        const val TYPE_DISCONNECT_PHONE = "DISCONNECT_PHONE"

        private const val AUTO_CANCEL_SECONDS = 30

        fun launchForFactoryReset(context: Context, method: ResetMethodType, requestedBy: String) {
            val intent = Intent(context, ConfirmActionActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                putExtra(EXTRA_ACTION_TYPE, TYPE_FACTORY_RESET)
                putExtra(EXTRA_RESET_METHOD, method.name)
                putExtra(EXTRA_REQUESTED_BY, requestedBy)
            }
            context.startActivity(intent)
        }

        fun launchLocalConfirmation(context: Context, actionType: String) {
            val intent = Intent(context, ConfirmActionActivity::class.java).apply {
                putExtra(EXTRA_ACTION_TYPE, actionType)
                putExtra(EXTRA_REQUESTED_BY, "TV Remote Control")
            }
            context.startActivity(intent)
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private var remainingSeconds = AUTO_CANCEL_SECONDS

    private val countdownTick = object : Runnable {
        override fun run() {
            remainingSeconds--
            val timerView = findViewById<TextView>(R.id.tvConfirmTimer)
            if (remainingSeconds <= 0) {
                TvBridgeRuntime.sessionManager.recordAuditEvent("Confirmation screen auto-cancelled (30s timeout)")
                finish()
            } else {
                timerView?.text = "Auto-cancels safely in ${remainingSeconds}s"
                handler.postDelayed(this, 1000L)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_confirm_action)
        bindIntent(intent)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent != null) {
            setIntent(intent)
            bindIntent(intent)
        }
    }

    private fun bindIntent(intent: Intent) {
        handler.removeCallbacks(countdownTick)
        remainingSeconds = AUTO_CANCEL_SECONDS

        val actionType = intent.getStringExtra(EXTRA_ACTION_TYPE) ?: TYPE_CLEAN_CACHE
        val requestedBy = intent.getStringExtra(EXTRA_REQUESTED_BY) ?: "Local TV Remote"
        val resetMethodRaw = intent.getStringExtra(EXTRA_RESET_METHOD)

        val tvBadge = findViewById<TextView>(R.id.tvConfirmBadge)
        val tvTitle = findViewById<TextView>(R.id.tvConfirmTitle)
        val tvRequester = findViewById<TextView>(R.id.tvConfirmRequester)
        val tvDetails = findViewById<TextView>(R.id.tvConfirmDetails)
        val tvTimer = findViewById<TextView>(R.id.tvConfirmTimer)
        val btnCancel = findViewById<Button>(R.id.btnCancelConfirm)
        val btnApprove = findViewById<Button>(R.id.btnApproveConfirm)

        tvRequester.text = "Requested by: $requestedBy"
        tvTimer.text = "Auto-cancels safely in ${remainingSeconds}s"

        when (actionType) {
            TYPE_FACTORY_RESET -> {
                val method = BridgeJsonCodec.parseResetMethod(resetMethodRaw)
                tvBadge.text = "DESTRUCTIVE OPERATION — PERMANENT DATA WIPE"
                tvTitle.text = "Confirm Authorized Factory Reset?"
                tvDetails.text = buildString {
                    append("WARNING: Proceeding will permanently erase all user data, accounts, ")
                    append("settings, and installed applications on this TV.\n\n")
                    append("Authorized API: ${method?.name ?: "UNSPECIFIED"}\n")
                    append("Keep TV connected to AC power until reboot completes.")
                }
                btnApprove.text = "Erase TV Now"
            }

            TYPE_DISCONNECT_PHONE -> {
                tvBadge.text = "SECURITY SESSION REVOCATION"
                tvTitle.text = "Disconnect Paired Phone?"
                tvDetails.text = "This immediately revokes the active encrypted session token and generates a fresh 6-digit pairing code."
                btnApprove.text = "Disconnect Phone"
            }

            else -> {
                tvBadge.text = "STORAGE MAINTENANCE CONFIRMATION"
                tvTitle.text = "Clean Cache & Open OS Storage Cleaner?"
                tvDetails.text = "This clears TV Reset Bridge temporary cache files immediately and opens Android's authorized system cache-cleaning prompt if supported by your TV firmware."
                btnApprove.text = "Clean Cache"
            }
        }

        // Default D-pad focus ALWAYS lands on Cancel for safety
        btnCancel.post { btnCancel.requestFocus() }

        btnCancel.setOnClickListener {
            TvBridgeRuntime.sessionManager.recordAuditEvent("Cancelled $actionType on TV confirmation screen")
            finish()
        }

        btnApprove.setOnClickListener {
            handler.removeCallbacks(countdownTick)
            executeConfirmedAction(actionType, resetMethodRaw)
        }

        handler.postDelayed(countdownTick, 1000L)
    }

    private fun executeConfirmedAction(actionType: String, resetMethodRaw: String?) {
        when (actionType) {
            TYPE_FACTORY_RESET -> {
                val method = BridgeJsonCodec.parseResetMethod(resetMethodRaw)
                if (method == null) {
                    Toast.makeText(this, "Factory Reset Not Supported: Missing method", Toast.LENGTH_LONG).show()
                    finish()
                    return
                }
                TvBridgeRuntime.sessionManager.recordAuditEvent("User approved FACTORY_RESET (${method.name}) on TV")
                val res = TvActionExecutor.executeAuthorizedResetNow(applicationContext, method)
                res.fold(
                    onSuccess = { msg ->
                        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                    },
                    onFailure = { err ->
                        TvBridgeRuntime.sessionManager.recordAuditEvent("Factory reset failed/blocked: ${err.message}")
                        Toast.makeText(this, err.message ?: "Factory Reset Not Supported", Toast.LENGTH_LONG).show()
                    }
                )
                finish()
            }

            TYPE_DISCONNECT_PHONE -> {
                TvBridgeRuntime.sessionManager.disconnectActiveSession("Revoked via TV confirmation screen")
                Toast.makeText(this, "Paired phone disconnected.", Toast.LENGTH_SHORT).show()
                finish()
            }

            else -> {
                val ownRes = TvActionExecutor.cleanBridgeCache(applicationContext)
                val sysRes = TvActionExecutor.launchSystemCacheCleaner(applicationContext)
                TvBridgeRuntime.sessionManager.recordAuditEvent("${ownRes.message} ${sysRes.message}")
                Toast.makeText(this, "${ownRes.message}\n${sysRes.message}", Toast.LENGTH_LONG).show()
                finish()
            }
        }
    }

    override fun onDestroy() {
        handler.removeCallbacks(countdownTick)
        super.onDestroy()
    }
}
