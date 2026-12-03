package com.palletpro.app

import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Built-in table of city coordinates used for "near me" distance
 * sorting — no network geocoding needed for these, so it stays
 * instant. Unknown cities simply get no distance. Since v1.0.19 the
 * table is the [CityData] country→cities dataset (600+ cities) merged
 * UNDER the original hand-checked entries below, which win on a name
 * clash.
 */
object Geo {
    val cities: Map<String, Pair<Double, Double>> = CityData.coordsByCity() + mapOf(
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
        "Calais" to (50.9513 to 1.8587),
        // Belgium
        "Brussels" to (50.8503 to 4.3517),
        "Antwerp" to (51.2194 to 4.4025),
        "Ghent" to (51.0543 to 3.7174),
        "Liège" to (50.6403 to 5.5714),
        // Germany
        "Berlin" to (52.5200 to 13.4050),
        "Munich" to (48.1351 to 11.5820),
        "Hamburg" to (53.5511 to 9.9937),
        "Frankfurt" to (50.1109 to 8.6821),
        "Cologne" to (50.9375 to 6.9603),
        "Düsseldorf" to (51.2277 to 6.7735),
        "Stuttgart" to (48.7758 to 9.1829),
        // Netherlands
        "Amsterdam" to (52.3676 to 4.9041),
        "Rotterdam" to (51.9244 to 4.4777),
        "Utrecht" to (52.0907 to 5.1214),
        "Eindhoven" to (51.4416 to 5.4697),
        "The Hague" to (52.0705 to 4.3007),
        // Italy
        "Rome" to (41.9028 to 12.4964),
        "Milan" to (45.4642 to 9.1900),
        "Turin" to (45.0703 to 7.6869),
        "Naples" to (40.8518 to 14.2681),
        "Bologna" to (44.4949 to 11.3426),
        // Spain
        "Madrid" to (40.4168 to -3.7038),
        "Barcelona" to (41.3874 to 2.1686),
        "Valencia" to (39.4699 to -0.3763),
        "Seville" to (37.3891 to -5.9845),
        "Bilbao" to (43.2630 to -2.9350),
        // Egypt
        "Cairo" to (30.0444 to 31.2357),
        "Alexandria" to (31.2001 to 29.9187),
        "Giza" to (30.0131 to 31.2089),
        "Mansoura" to (31.0409 to 31.3785),
        "Tanta" to (30.7865 to 31.0004)
    )

    /**
     * Country-capital coordinates, keyed by the country's name in any of
     * the spellings users may store (English / French / Spanish / Italian /
     * Arabic). Used as a distance fallback when the CITY is not in the
     * table but the country is known.
     */
    private val countryCapitals: Map<String, Pair<Double, Double>> = mapOf(
        "france" to (48.8566 to 2.3522), "francia" to (48.8566 to 2.3522), "فرنسا" to (48.8566 to 2.3522),
        "belgium" to (50.8503 to 4.3517), "belgique" to (50.8503 to 4.3517), "belgië" to (50.8503 to 4.3517),
        "belgio" to (50.8503 to 4.3517), "bélgica" to (50.8503 to 4.3517), "بلجيكا" to (50.8503 to 4.3517),
        "germany" to (52.5200 to 13.4050), "deutschland" to (52.5200 to 13.4050),
        "allemagne" to (52.5200 to 13.4050), "alemania" to (52.5200 to 13.4050),
        "germania" to (52.5200 to 13.4050), "ألمانيا" to (52.5200 to 13.4050),
        "netherlands" to (52.3676 to 4.9041), "nederland" to (52.3676 to 4.9041),
        "pays-bas" to (52.3676 to 4.9041), "paesi bassi" to (52.3676 to 4.9041),
        "holanda" to (52.3676 to 4.9041), "هولندا" to (52.3676 to 4.9041),
        "italy" to (41.9028 to 12.4964), "italia" to (41.9028 to 12.4964),
        "italie" to (41.9028 to 12.4964), "إيطاليا" to (41.9028 to 12.4964),
        "spain" to (40.4168 to -3.7038), "españa" to (40.4168 to -3.7038),
        "espagne" to (40.4168 to -3.7038), "spagna" to (40.4168 to -3.7038),
        "إسبانيا" to (40.4168 to -3.7038),
        "egypt" to (30.0444 to 31.2357), "égypte" to (30.0444 to 31.2357),
        "egipto" to (30.0444 to 31.2357), "egitto" to (30.0444 to 31.2357),
        "مصر" to (30.0444 to 31.2357),
        // v1.0.19 dataset countries
        "portugal" to (38.722 to -9.139), "البرتغال" to (38.722 to -9.139),
        "poland" to (52.230 to 21.011), "polska" to (52.230 to 21.011),
        "بولندا" to (52.230 to 21.011),
        "romania" to (44.427 to 26.103), "românia" to (44.427 to 26.103),
        "رومانيا" to (44.427 to 26.103),
        "austria" to (48.208 to 16.374), "österreich" to (48.208 to 16.374),
        "النمسا" to (48.208 to 16.374),
        "united kingdom" to (51.507 to -0.128), "great britain" to (51.507 to -0.128),
        "uk" to (51.507 to -0.128), "المملكة المتحدة" to (51.507 to -0.128),
        "بريطانيا" to (51.507 to -0.128),
        "ireland" to (53.350 to -6.260), "irlande" to (53.350 to -6.260),
        "أيرلندا" to (53.350 to -6.260),
        "switzerland" to (46.948 to 7.447), "suisse" to (46.948 to 7.447),
        "schweiz" to (46.948 to 7.447), "سويسرا" to (46.948 to 7.447),
        "greece" to (37.984 to 23.728), "grèce" to (37.984 to 23.728),
        "اليونان" to (37.984 to 23.728),
        "czechia" to (50.076 to 14.437), "czech republic" to (50.076 to 14.437),
        "التشيك" to (50.076 to 14.437),
        "hungary" to (47.498 to 19.040), "magyarország" to (47.498 to 19.040),
        "المجر" to (47.498 to 19.040),
        "slovakia" to (48.148 to 17.107), "slovensko" to (48.148 to 17.107),
        "سلوفاكيا" to (48.148 to 17.107),
        "denmark" to (55.676 to 12.568), "danmark" to (55.676 to 12.568),
        "الدنمارك" to (55.676 to 12.568),
        "sweden" to (59.329 to 18.069), "sverige" to (59.329 to 18.069),
        "السويد" to (59.329 to 18.069)
    )

    /** A listing/request with an empty or French country counts as France
     *  (all pre-country-field data is French). */
    fun isFrance(country: String): Boolean {
        val c = country.trim().lowercase()
        return c.isEmpty() || c == "france" || c == "francia" || c == "فرنسا"
    }

    fun capitalCoords(country: String): Pair<Double, Double>? =
        countryCapitals[country.trim().lowercase()]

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

    /**
     * Distance from the user to a listing/request: city coordinates when
     * the city is in the table, otherwise the country's capital as an
     * approximation; null when neither is known (label hidden gracefully).
     */
    fun distanceTo(userLat: Double, userLon: Double, city: String, country: String): Double? {
        if (userLat == 0.0 && userLon == 0.0) return null
        val c = coords(city) ?: capitalCoords(country) ?: return null
        return distanceKm(userLat, userLon, c.first, c.second)
    }

    /** Nearest known city to coordinates (name to its distance in km). */
    fun nearestCity(lat: Double, lon: Double): Pair<String, Double>? =
        cities.map { (name, c) -> name to distanceKm(lat, lon, c.first, c.second) }
            .minByOrNull { it.second }
}
