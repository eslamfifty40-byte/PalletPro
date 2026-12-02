package com.palletpro.app

import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Small built-in table of French city coordinates (seeded / common trading
 * cities) used for "near me" distance sorting — no network geocoding needed
 * for these, so it stays instant. Unknown cities simply get no distance.
 */
object Geo {
    val cities: Map<String, Pair<Double, Double>> = mapOf(
        "Paris" to (48.8566 to 2.3522),
        "Lyon" to (45.7640 to 4.8357),
        "Lille" to (50.6292 to 3.0573),
        "Marseille" to (43.2965 to 5.3698),
        "Bordeaux" to (44.8378 to -0.5792),
        "Nantes" to (47.2184 to -1.5536),
        "Strasbourg" to (48.5734 to 7.7521),
        "Toulouse" to (43.6047 to 1.4442),
        "Nice" to (43.7102 to 7.2620),
        "Montpellier" to (43.6108 to 3.8767),
        "Rennes" to (48.1173 to -1.6778),
        "Grenoble" to (45.1885 to 5.7245),
        "Rouen" to (49.4432 to 1.0993),
        "Toulon" to (43.1242 to 5.9280),
        "Dijon" to (47.3220 to 5.0415),
        "Le Havre" to (49.4944 to 0.1079),
        "Clermont-Ferrand" to (45.7772 to 3.0870),
        "Orléans" to (47.9029 to 1.9039),
        "Metz" to (49.1193 to 6.1757),
        "Nancy" to (48.6921 to 6.1844),
        "Perpignan" to (42.6887 to 2.8948),
        "Caen" to (49.1829 to -0.3707),
        "Limoges" to (45.8336 to 1.2611),
        "Amiens" to (49.8941 to 2.2958),
        "Reims" to (49.2583 to 4.0317),
        "Brest" to (48.3904 to -4.4861),
        "Poitiers" to (46.5802 to 0.3404),
        "Mulhouse" to (47.7508 to 7.3359),
        "Saint-Étienne" to (45.4397 to 4.3872),
        "Angers" to (47.4784 to -0.5632),
        "Avignon" to (43.9493 to 4.8055),
        "Valence" to (44.9334 to 4.8924),
        "Tours" to (47.3941 to 0.6848),
        "Lens" to (50.4289 to 2.8318),
        "Calais" to (50.9513 to 1.8587)
    )

    fun coords(city: String): Pair<Double, Double>? =
        cities.entries.firstOrNull { it.key.equals(city.trim(), ignoreCase = true) }?.value

    fun distanceKm(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 6371.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat / 2) * sin(dLat / 2) +
            cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) *
            sin(dLon / 2) * sin(dLon / 2)
        return 2 * r * atan2(sqrt(a), sqrt(1 - a))
    }

    /** Distance from the user to a listing/request city, or null if unknown. */
    fun distanceToCity(userLat: Double, userLon: Double, city: String): Double? {
        if (userLat == 0.0 && userLon == 0.0) return null
        val c = coords(city) ?: return null
        return distanceKm(userLat, userLon, c.first, c.second)
    }

    /** Nearest known city to coordinates (name to its distance in km). */
    fun nearestCity(lat: Double, lon: Double): Pair<String, Double>? =
        cities.map { (name, c) -> name to distanceKm(lat, lon, c.first, c.second) }
            .minByOrNull { it.second }
}
