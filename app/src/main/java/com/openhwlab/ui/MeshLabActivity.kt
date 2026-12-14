package com.openhwlab.ui

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import com.openhwlab.BuildConfig
import com.openhwlab.R
import com.openhwlab.core.ExternalLinks
import com.openhwlab.core.MeshLabManager
import com.openhwlab.core.ThemeMode
import com.openhwlab.databinding.ActivityMeshLabBinding
import com.openhwlab.core.OhlLog

/**
 * Mesh Labs UI: discover peers on the LAN, join/leave lab rooms, and view who is on the
 * mesh. This is the entry point to the distributed mesh-computing phase (see MESH_LABS.md).
 *
 * Nothing here talks to Ptilo's servers. All traffic stays on the local network unless the
 * user manually adds a remote peer.
 */
class MeshLabActivity : AppCompatActivity() {

    private lateinit var b: ActivityMeshLabBinding
    private val mesh by lazy { MeshLabManager }

    override fun onCreate(savedInstanceState: Bundle?) {
        if (ThemeMode.isLight(this)) setTheme(R.style.Theme_OpenHardwareLab_Day)
        super.onCreate(savedInstanceState)
        b = ActivityMeshLabBinding.inflate(layoutInflater)
        setContentView(b.root)

        b.meshDeviceId.text = "device id: ${mesh.deviceId}"
        b.meshStatus.text = "idle"

        b.btnMeshClose.setOnClickListener { finish() }

        b.btnMeshStart.setOnClickListener {
            mesh.start(applicationContext)
            b.meshStatus.text = "running • device ${mesh.deviceId}"
            b.meshStatus.setTextColor(android.graphics.Color.parseColor("#12855B"))
            refreshPeers()
            toast("Mesh started")
        }

        b.btnMeshStop.setOnClickListener {
            mesh.stop()
            b.meshStatus.text = "stopped"
            b.meshStatus.setTextColor(android.graphics.Color.parseColor("#5B6774"))
            b.meshPeersList.text = "no peers"
            b.meshRoomsList.text = "no rooms"
            toast("Mesh stopped")
        }

        b.btnMeshRefresh.setOnClickListener { refreshPeers() }

        b.btnMeshJoinRoom.setOnClickListener {
            val id = b.meshRoomId.text.toString().trim()
            if (id.isEmpty()) { toast("Enter a room id"); return@setOnClickListener }
            val pass = b.meshRoomPass.text.toString().trim()
            mesh.joinRoom(id, if (pass.isEmpty()) null else pass)
            b.meshRoomPass.setText("")
            renderRooms()
            toast("Joined room $id")
        }

        b.btnMeshLeaveRoom.setOnClickListener {
            val id = b.meshRoomId.text.toString().trim()
            if (id.isEmpty()) { toast("Enter a room id"); return@setOnClickListener }
            mesh.leaveRoom(id)
            renderRooms()
            toast("Left room $id")
        }

        b.btnMeshAddPeer.setOnClickListener {
            val spec = b.meshManualHost.text.toString().trim()
            if (spec.isEmpty()) { toast("Enter host:port"); return@setOnClickListener }
            val parts = spec.split(":")
            val host = parts.first()
            val port = if (parts.size > 1) parts.last().toIntOrNull() ?: 47820 else 47820
            mesh.addManualPeer(host, port)
            b.meshManualHost.setText("")
            refreshPeers()
            toast("Added peer $spec")
        }

        // Remote-compute opt-in: off by default; peers can only offload to this device if on.
        b.meshAllowRemoteCompute.isChecked = mesh.allowRemoteCompute(applicationContext)
        b.meshAllowRemoteCompute.setOnCheckedChangeListener { _, checked ->
            mesh.setAllowRemoteCompute(applicationContext, checked)
            toast(if (checked) "Remote compute allowed" else "Remote compute disabled")
        }

        // Prefer local only: never use an online relay.
        b.meshPreferLocal.isChecked = mesh.preferLocalOnly(applicationContext)
        b.meshPreferLocal.setOnCheckedChangeListener { _, checked ->
            mesh.setPreferLocalOnly(applicationContext, checked)
            toast(if (checked) "Local-only mesh" else "Local + online relay")
        }

        // Relay mode: volunteer as a relay for peers behind NAT.
        b.meshRelayMode.isChecked = mesh.isRelayMode(applicationContext)
        b.meshRelayMode.setOnCheckedChangeListener { _, checked ->
            mesh.setRelayMode(applicationContext, checked)
            toast(if (checked) "Relay mode on" else "Relay mode off")
        }

        renderRooms()
        renderPeers()
    }

    override fun onDestroy() {
        mesh.stop()
        super.onDestroy()
    }

    private fun refreshPeers() {
        renderPeers()
    }

    private fun renderRooms() {
        val rooms = mesh.myRooms()
        b.meshRoomsList.text = if (rooms.isEmpty()) "no rooms joined"
        else rooms.joinToString(", ")
    }

    private fun renderPeers() {
        val peers = mesh.peers()
        if (peers.isEmpty()) {
            b.meshPeersList.text = "no peers discovered yet"
            return
        }
        b.meshPeersList.text = peers.joinToString("\n") { p ->
            "${p.name} (${p.deviceId}) — ${p.host}:${p.port} — ${p.abi} SDK${p.sdk} — rooms:${p.rooms.joinToString(",")}"
        }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    private companion object {
        fun start(ctx: Context) {
            ctx.startActivity(Intent(ctx, MeshLabActivity::class.java))
        }
    }
}
