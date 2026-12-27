package com.otisexecutionsystems.chaseingreen

import android.app.Application
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import java.time.Instant
import org.junit.Rule
import org.junit.Test

/** Isolated rendering journey. Test data only. No account, network or order access. */
class DiscoverJourneyTest {
    @get:Rule val compose = createComposeRule()

    @Suppress("UNCHECKED_CAST")
    private fun seed(model: ChaseModel, name: String, value: Any) {
        val field = model.javaClass.getDeclaredField(name + "\$delegate").apply { isAccessible = true }
        (field.get(model) as MutableState<Any?>).value = value
    }

    @Test fun openFilterAndTap() {
        val model = ChaseModel(ApplicationProvider.getApplicationContext<Application>())
        val now = Instant.now()
        val first = ScanRow("TEST/USD", 12.5, now, now.plusSeconds(180), true,"informational",
            null,null,null,null,null,1.2,provider="kraken",identity="kraken:TESTUSD:spot",product="spot",asset="CRYPTO")
        seed(model,"customer",Customer("fixture",null,"gold",true,false,false,false))
        foregroundProviders.forEach { model.movementLoading[it] = true }
        val products = listOf("equity","spot","PERPETUAL","CFD","perpetual","spot","spot")
        movementProviders.forEachIndexed { index, source ->
            val row = first.copy(provider=source, symbol="TEST$index", native=if (index == 0) "12345" else "NATIVE$index",
                product=products[index], identity="$source:$index")
            model.movementCache[source] = listOf(row, row.copy(symbol="EVEN$index",identity="even$index",momentum=0.0),
                row.copy(symbol="FALL$index",identity="fall$index",momentum=-1.25))
            model.movementRetry[source] = Long.MAX_VALUE
        }
        compose.setContent {
            ChaseTheme {
                Surface(Modifier.fillMaxSize().systemBarsPadding().padding(12.dp)) {
                    if (model.movementTicket == null) DiscoverOpportunities(model) {
                        check(it == ChaseDestination.NEW_TRADE)
                    } else NewTradeEntry(model)
                }
            }
        }
        compose.onNodeWithText("Sort ·",substring=true).performClick()
        compose.onNodeWithText("Volume").performClick()
        compose.onNodeWithText("Search ticker").performTextInput("native6")
        compose.onNodeWithText("TEST6\n", substring = true).assertIsDisplayed()
        compose.onNodeWithText("TEST0\n", substring = true).assertDoesNotExist()
        compose.onNode(hasSetTextAction()).performTextClearance()
        compose.onNode(hasSetTextAction()).performImeAction()
        compose.onNodeWithText("Long").performClick()
        compose.onNodeWithText("EVEN0\n", substring = true).assertDoesNotExist()
        compose.onNodeWithText("TEST0\n", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Short").performClick()
        compose.onNodeWithText("FALL0\n", substring = true).assertIsDisplayed()
        compose.onNodeWithText("TEST0\n", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Both").performClick()
        compose.onNodeWithText("EVEN0\n", substring = true).assertIsDisplayed()
        movementProviders.forEachIndexed { index, source ->
            compose.onNodeWithText("Exchange ·",substring=true).performClick()
            compose.onNodeWithText(marketSource(source)).performScrollTo().performClick()
            compose.onNodeWithText("TEST$index\n", substring = true).performClick()
            compose.onNodeWithText("Quick Trade Entry").assertIsDisplayed()
            compose.onNodeWithText(if (index == 0) "12345" else "NATIVE$index").performScrollTo().assertIsDisplayed()
            compose.runOnIdle {
                check(model.movementTicket == model.movementCache[source]!!.first().instrument())
                model.movementTicket = null
            }
        }
    }

    @Test fun unknownMovementSurvivesDirectionAndExpansion() {
        val model = ChaseModel(ApplicationProvider.getApplicationContext<Application>())
        seed(model,"customer",Customer("fixture",null,"gold",true,false,false,false))
        val now = Instant.now()
        movementProviders.forEach { model.movementRetry[it] = Long.MAX_VALUE }
        val rows = (10..21).map {
            ScanRow("SYM$it", 1.0, now, now.plusSeconds(180), true, "informational",
                null,null,null,null,null,null,provider="kraken",product="spot")
        }
        model.movementCache["kraken"] = rows
        compose.setContent { ChaseTheme { DiscoverOpportunities(model) {} } }
        compose.onNodeWithText("Short").performClick()
        compose.onNodeWithText("SYM10\n", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Movement unavailable").assertIsDisplayed()
        val strip = compose.onNode(hasScrollToIndexAction() and hasAnyChild(hasText("—", substring = true)))
        strip.performScrollToIndex(10)
        compose.onNodeWithText("View All (12)").performScrollTo().performClick()
        strip.performScrollToIndex(11)
        compose.onNodeWithText("SYM21\n", substring = true).performScrollTo().assertIsDisplayed()
        compose.runOnIdle { model.movementCache["kraken"] = rows.map { it.copy(price=2.0) } }
        compose.onNodeWithText("SYM21\n", substring = true).assertIsDisplayed().performClick()
        compose.runOnIdle { check(model.movementTicket == rows.last().instrument()) }
    }
}
