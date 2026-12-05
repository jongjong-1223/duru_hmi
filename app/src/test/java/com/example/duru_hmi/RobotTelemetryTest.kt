package com.example.duru_hmi

import com.example.duru_hmi.model.DuruStatus
import com.example.duru_hmi.model.ParamSnapshot
import com.example.duru_hmi.model.Telemetry
import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class RobotTelemetryTest {
    private val gson = Gson()

    @Test
    fun readsPoseMotionAndPathsWithRosTimestamps() {
        val frame = gson.fromJson(
            """
            {
              "clock_ns": 1796494588123456789,
              "uwb": {"status": 0, "dx": 4.5, "dy": 0.25, "dpsi": 0.12, "stamp_ns": 1796494588111111111},
              "follower": {"v": null, "omega": 0.12, "stamp_ns": 1796494588120000000},
              "paths": {
                "stamp_ns": 1796494588122222222, "frame_id": "base_link",
                "leader_path": [[2.0, 0.1]], "reference": [[1.0, 0.2]], "predicted_path": [[0.3, 0.4]]
              }
            }
            """.trimIndent(),
            Telemetry::class.java
        )

        assertEquals(1796494588123456789L, frame.clockNs)
        assertEquals(4.5, frame.uwb!!.dx!!, 1e-9)
        assertEquals(1796494588111111111L, frame.uwb.stampNs)
        assertEquals(0.12, frame.follower!!.omega!!, 1e-9)
        assertNull(frame.follower.v)
        assertEquals("base_link", frame.paths!!.frameId)
        assertEquals(listOf(0.3, 0.4), frame.paths.predictedPath!!.single())
    }

    @Test
    fun staleStatusAndAbsentPredictionStayUnavailable() {
        val status = gson.fromJson("""{"state":"","state_valid":false,"state_stamp_ns":123}""", DuruStatus::class.java)
        val telemetry = gson.fromJson("""{"paths":{"frame_id":"base_link","reference":[[1,0]]}}""", Telemetry::class.java)
        val snapshot = gson.fromJson("""{"revision":4,"values":{"bumper_gap":1.5}}""", ParamSnapshot::class.java)

        assertFalse(status.stateValid)
        assertEquals(123L, status.stateStampNs)
        assertNull(telemetry.paths!!.predictedPath)
        assertEquals(4L, snapshot.revision)
        assertEquals(1.5, snapshot.values.getValue("bumper_gap"), 1e-9)
    }
}
