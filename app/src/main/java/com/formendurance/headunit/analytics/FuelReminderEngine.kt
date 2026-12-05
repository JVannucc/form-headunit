package com.formendurance.headunit.analytics

data class FuelAlert(
    val kind: String, // "drink" | "eat"
    val message: String,
    val triggeredAtMs: Long = System.currentTimeMillis()
)

/**
 * Smart Eat / Drink fueling reminder engine matching Form Endurance's trainer cues
 * ("Time to drink" / "Time to eat"). Fires on elapsed time OR kJ burned.
 */
class FuelReminderEngine(
    private val drinkIntervalSec: Int = 15 * 60,
    private val eatIntervalSec: Int = 30 * 60,
    private val eatIntervalKj: Int = 450
) {
    private var lastDrinkSec = 0
    private var lastEatSec = 0
    private var lastEatKj = 0
    private var activeAlert: FuelAlert? = null

    fun reset() {
        lastDrinkSec = 0
        lastEatSec = 0
        lastEatKj = 0
        activeAlert = null
    }

    fun dismiss() {
        activeAlert = null
    }

    fun tick(movingSec: Int, workKj: Int): FuelAlert? {
        val cur = activeAlert
        if (cur != null) {
            // Auto-hide after 12 seconds if rider doesn't tap it
            if (System.currentTimeMillis() - cur.triggeredAtMs > 12_000L) {
                activeAlert = null
            }
            return activeAlert
        }

        if (movingSec >= eatIntervalSec && (movingSec - lastEatSec >= eatIntervalSec || (workKj - lastEatKj >= eatIntervalKj && movingSec - lastEatSec >= 900))) {
            lastEatSec = movingSec
            lastEatKj = workKj
            activeAlert = FuelAlert("eat", "TIME TO EAT · FUEL UP")
            return activeAlert
        }

        if (movingSec >= drinkIntervalSec && movingSec - lastDrinkSec >= drinkIntervalSec) {
            lastDrinkSec = movingSec
            activeAlert = FuelAlert("drink", "TIME TO DRINK · HYDRATE")
            return activeAlert
        }

        return null
    }
}
