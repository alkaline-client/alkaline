package alkaline.ui.theme

import alkaline.client.modules.Module
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder

/**
 * One glyph per built-in module, original 24dp stroke drawings in the same hand as [AlkalineIcons]. Modules
 * without one (a plugin's) fall back to their initial where they are shown.
 */
object ModuleIcons {
    private fun icon(name: String, block: PathBuilder.() -> Unit) = AlkalineIcons.icon(name, true, block)

    private fun PathBuilder.roundRect(left: Float, top: Float, right: Float, bottom: Float, r: Float) {
        moveTo(left + r, top); lineTo(right - r, top); arcTo(r, r, 0f, false, true, right, top + r)
        lineTo(right, bottom - r); arcTo(r, r, 0f, false, true, right - r, bottom)
        lineTo(left + r, bottom); arcTo(r, r, 0f, false, true, left, bottom - r)
        lineTo(left, top + r); arcTo(r, r, 0f, false, true, left + r, top); close()
    }

    private fun PathBuilder.circle(x: Float, y: Float, r: Float) {
        moveTo(x + r, y); arcTo(r, r, 0f, true, true, x - r, y); arcTo(r, r, 0f, true, true, x + r, y)
    }

    private fun PathBuilder.dot(x: Float, y: Float) {
        moveTo(x, y); lineTo(x + 0.01f, y)
    }

    /** A monitor with a frame-time trace. */
    private val Fps = icon("Fps") {
        roundRect(3f, 4.5f, 21f, 16.5f, 2f)
        moveTo(9f, 20f); lineTo(15f, 20f)
        moveTo(6.5f, 12.5f); lineTo(9f, 10f); lineTo(12f, 12f); lineTo(14.5f, 8.5f); lineTo(17.5f, 10.5f)
    }

    /** A map pin. */
    private val Coordinates = icon("Coordinates") {
        moveTo(12f, 21f); curveTo(12f, 21f, 5f, 15f, 5f, 9.5f); arcTo(7f, 7f, 0f, false, true, 19f, 9.5f)
        curveTo(19f, 15f, 12f, 21f, 12f, 21f); close()
        circle(12f, 9.5f, 2.5f)
    }

    /** A mouse with click marks beside it. */
    private val Cps = icon("Cps") {
        moveTo(9.5f, 12f); arcTo(5f, 5f, 0f, false, true, 19.5f, 12f); lineTo(19.5f, 16f)
        arcTo(5f, 5f, 0f, false, true, 9.5f, 16f); close()
        moveTo(14.5f, 7f); lineTo(14.5f, 11.5f)
        moveTo(3.5f, 6.5f); lineTo(5.5f, 8f); moveTo(3f, 11.5f); lineTo(5.5f, 11.5f); moveTo(7.5f, 3f); lineTo(8.2f, 5.2f)
    }

    /** A speedometer. */
    private val Speed = icon("Speed") {
        moveTo(4.5f, 17f); arcTo(8.5f, 8.5f, 0f, true, true, 19.5f, 17f)
        moveTo(12f, 13f); lineTo(15.5f, 9.5f)
        circle(12f, 13f, 0.6f)
    }

    /** W, A, S and D. */
    private val Keystrokes = icon("Keystrokes") {
        roundRect(9.25f, 4f, 14.75f, 9.5f, 1.2f)
        roundRect(3f, 11.5f, 8.5f, 17f, 1.2f)
        roundRect(9.25f, 11.5f, 14.75f, 17f, 1.2f)
        roundRect(15.5f, 11.5f, 21f, 17f, 1.2f)
        moveTo(6f, 20.5f); lineTo(18f, 20.5f)
    }

    /** Signal bars. */
    private val Ping = icon("Ping") {
        moveTo(5f, 19f); lineTo(5f, 16f)
        moveTo(10f, 19f); lineTo(10f, 12.5f)
        moveTo(15f, 19f); lineTo(15f, 9f)
        moveTo(20f, 19f); lineTo(20f, 5f)
    }

    private val Clock = icon("Clock") {
        circle(12f, 12f, 9f)
        moveTo(12f, 7f); lineTo(12f, 12f); lineTo(15.5f, 14f)
    }

    /** Two rack units. */
    private val Server = icon("Server") {
        roundRect(4f, 4f, 20f, 10.5f, 2f)
        roundRect(4f, 13.5f, 20f, 20f, 2f)
        dot(7.5f, 7.25f); dot(7.5f, 16.75f)
        moveTo(12f, 7.25f); lineTo(16.5f, 7.25f); moveTo(12f, 16.75f); lineTo(16.5f, 16.75f)
    }

    /** A round-bottomed flask, half full. */
    private val Potions = icon("Potions") {
        moveTo(9.5f, 3f); lineTo(14.5f, 3f)
        moveTo(10.5f, 3f); lineTo(10.5f, 8.7f); arcTo(6.5f, 6.5f, 0f, true, false, 13.5f, 8.7f); lineTo(13.5f, 3f)
        moveTo(6.2f, 14f); lineTo(17.8f, 14f)
    }

    private val Notifications = icon("Notifications") {
        moveTo(6f, 16.5f); lineTo(6f, 11f); arcTo(6f, 6f, 0f, false, true, 18f, 11f); lineTo(18f, 16.5f)
        lineTo(19.5f, 18f); lineTo(4.5f, 18f); close()
        moveTo(10f, 20.5f); arcTo(2.2f, 2.2f, 0f, false, false, 14f, 20.5f)
    }

    /** A sidebar: lines of text with their scores. */
    private val Scoreboard = icon("Scoreboard") {
        roundRect(4f, 3.5f, 20f, 20.5f, 2f)
        moveTo(7.5f, 8f); lineTo(13f, 8f); moveTo(7.5f, 12f); lineTo(13f, 12f); moveTo(7.5f, 16f); lineTo(13f, 16f)
        dot(16.5f, 8f); dot(16.5f, 12f); dot(16.5f, 16f)
    }

    private val Chat = icon("Chat") {
        moveTo(8f, 16f); lineTo(5.5f, 20f); lineTo(5.5f, 16f)
        roundRect(3f, 4.5f, 21f, 16f, 3f)
        moveTo(7.5f, 9f); lineTo(16.5f, 9f); moveTo(7.5f, 12f); lineTo(13f, 12f)
    }

    /** A heart: health first among the bars it shows. */
    private val Status = icon("Status") {
        moveTo(12f, 20f); lineTo(4.2f, 11.6f); arcTo(4.5f, 4.5f, 0f, true, true, 12f, 7.2f)
        arcTo(4.5f, 4.5f, 0f, true, true, 19.8f, 11.6f); close()
    }

    /** Three slots, the middle one selected. */
    private val Hotbar = icon("Hotbar") {
        roundRect(2.5f, 8f, 8.5f, 14f, 1.2f)
        roundRect(9f, 8f, 15f, 14f, 1.2f)
        roundRect(15.5f, 8f, 21.5f, 14f, 1.2f)
        moveTo(10f, 17.5f); lineTo(14f, 17.5f)
    }

    private val Zoom = icon("Zoom") {
        circle(10.5f, 10.5f, 6.5f)
        moveTo(15.3f, 15.3f); lineTo(20.5f, 20.5f)
        moveTo(10.5f, 8f); lineTo(10.5f, 13f); moveTo(8f, 10.5f); lineTo(13f, 10.5f)
    }

    /** Something in motion: a ball and the lines it leaves behind. */
    private val Animations = icon("Animations") {
        circle(16f, 12f, 4.5f)
        moveTo(3f, 8f); lineTo(9f, 8f); moveTo(2f, 12f); lineTo(9f, 12f); moveTo(3f, 16f); lineTo(9f, 16f)
    }

    /** Double chevron: moving on by itself. */
    private val ToggleSprint = icon("ToggleSprint") {
        moveTo(5f, 6f); lineTo(11f, 12f); lineTo(5f, 18f)
        moveTo(12f, 6f); lineTo(18f, 12f); lineTo(12f, 18f)
    }

    /** A measured distance between two stops. */
    private val Reach = icon("Reach") {
        moveTo(3f, 7.5f); lineTo(3f, 16.5f); moveTo(21f, 7.5f); lineTo(21f, 16.5f)
        moveTo(6f, 12f); lineTo(18f, 12f)
        moveTo(8.5f, 9.5f); lineTo(6f, 12f); lineTo(8.5f, 14.5f)
        moveTo(15.5f, 9.5f); lineTo(18f, 12f); lineTo(15.5f, 14.5f)
    }

    /** A bolt: hits landing one after another. */
    private val Combo = icon("Combo") {
        moveTo(13.5f, 3f); lineTo(5.5f, 13.5f); lineTo(11.5f, 13.5f); lineTo(10.5f, 21f); lineTo(18.5f, 10.5f)
        lineTo(12.5f, 10.5f); close()
    }

    private val Target = icon("Target") {
        circle(12f, 12f, 7.5f)
        circle(12f, 12f, 3f)
        moveTo(12f, 2f); lineTo(12f, 4.5f); moveTo(12f, 19.5f); lineTo(12f, 22f)
        moveTo(2f, 12f); lineTo(4.5f, 12f); moveTo(19.5f, 12f); lineTo(22f, 12f)
    }

    private val Armor = icon("Armor") {
        moveTo(12f, 3f); lineTo(19f, 6f); lineTo(19f, 11.5f); curveTo(19f, 16f, 15.5f, 19.5f, 12f, 21f)
        curveTo(8.5f, 19.5f, 5f, 16f, 5f, 11.5f); lineTo(5f, 6f); close()
    }

    /** A stack: one item counted over another. */
    private val Items = icon("Items") {
        roundRect(8f, 8f, 20f, 20f, 2f)
        moveTo(4f, 15.5f); lineTo(4f, 6f); arcTo(2f, 2f, 0f, false, true, 6f, 4f); lineTo(15.5f, 4f)
        moveTo(11.5f, 14f); lineTo(16.5f, 14f)
    }

    private val Freelook = icon("Freelook") {
        moveTo(2.5f, 12f); curveTo(5f, 7f, 8.5f, 5f, 12f, 5f); curveTo(15.5f, 5f, 19f, 7f, 21.5f, 12f)
        curveTo(19f, 17f, 15.5f, 19f, 12f, 19f); curveTo(8.5f, 19f, 5f, 17f, 2.5f, 12f); close()
        circle(12f, 12f, 3f)
    }

    /** Corner brackets around a body. */
    private val Hitboxes = icon("Hitboxes") {
        moveTo(4f, 9f); lineTo(4f, 4f); lineTo(9f, 4f); moveTo(15f, 4f); lineTo(20f, 4f); lineTo(20f, 9f)
        moveTo(20f, 15f); lineTo(20f, 20f); lineTo(15f, 20f); moveTo(9f, 20f); lineTo(4f, 20f); lineTo(4f, 15f)
        roundRect(9.5f, 9.5f, 14.5f, 14.5f, 1f)
    }

    /** A block's edges. */
    private val BlockOutline = icon("BlockOutline") {
        moveTo(12f, 3f); lineTo(20f, 7.5f); lineTo(20f, 16.5f); lineTo(12f, 21f); lineTo(4f, 16.5f); lineTo(4f, 7.5f)
        close()
        moveTo(4f, 7.5f); lineTo(12f, 12f); lineTo(20f, 7.5f); moveTo(12f, 12f); lineTo(12f, 21f)
    }

    private val byId: Map<String, ImageVector> = mapOf(
        "fps" to Fps, "coordinates" to Coordinates, "cps" to Cps, "speed" to Speed, "keystrokes" to Keystrokes,
        "ping" to Ping, "clock" to Clock, "server" to Server, "music" to AlkalineIcons.Music, "potions" to Potions,
        "notifications" to Notifications, "scoreboard" to Scoreboard, "chat" to Chat, "status" to Status,
        "hotbar" to Hotbar, "zoom" to Zoom, "animations" to Animations, "toggle_sprint" to ToggleSprint,
        "reach" to Reach, "combo" to Combo, "target" to Target, "armor" to Armor, "items" to Items,
        "freelook" to Freelook, "hitboxes" to Hitboxes, "block_outline" to BlockOutline,
    )

    /** The module's glyph, or null for a module without one. */
    fun of(module: Module): ImageVector? = byId[module.id()]
}
