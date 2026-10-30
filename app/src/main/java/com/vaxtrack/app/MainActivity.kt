package com.vaxtrack.app

import android.content.Context
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.time.LocalDate
import java.time.Period
import java.time.format.DateTimeFormatter

private val Ink = Color(0xFF1A2E2A)
private val Teal = Color(0xFF176B5B)
private val Mint = Color(0xFFE4F2EC)
private val Sand = Color(0xFFF8F7F2)
private val Amber = Color(0xFFF3B863)

data class VaccineDose(val id: String, val vaccine: String, val timing: String, val protectsAgainst: String)

private fun formatDob(input: String): String {
    val digits = input.filter(Char::isDigit).take(8)
    return buildString {
        digits.forEachIndexed { index, char ->
            if (index == 2 || index == 4) append('/')
            append(char)
        }
    }
}

private data class RemoteSnapshot(val records: Set<String>, val childName: String?, val dob: String?)

/** Small REST client so the app only embeds Supabase's publishable key, never a privileged key. */
private class SupabaseSync(private val prefs: android.content.SharedPreferences) {
    private val root = BuildConfig.SUPABASE_URL
    private val apiKey = BuildConfig.SUPABASE_PUBLISHABLE_KEY

    suspend fun synchronize(localRecords: Set<String>, childName: String, dob: String): RemoteSnapshot? = withContext(Dispatchers.IO) {
        runCatching {
            val code = prefs.getString("family_access_code", null) ?: return@runCatching null
            val remote = readFamily(code)
            val lastSynced = prefs.getStringSet("supabase_synced_records", emptySet()) ?: emptySet()
            val merged = localRecords + (remote.records - (lastSynced - localRecords))
            writeFamily(code, merged, if (childName.isBlank()) remote.childName.orEmpty() else childName, if (dob.isBlank()) remote.dob.orEmpty() else dob)
            prefs.edit().putStringSet("supabase_synced_records", merged).apply()
            RemoteSnapshot(merged, remote.childName, remote.dob)
        }.onFailure { Log.w("VaxTrack", "Supabase sync unavailable", it) }.getOrNull()
    }

    suspend fun connectFamily(code: String, localRecords: Set<String>, childName: String, dob: String): Result<RemoteSnapshot> = withContext(Dispatchers.IO) { runCatching {
        require(code.matches(Regex("\\d{8}"))) { "Use exactly 8 digits." }
        val remote = runCatching { readFamily(code) }.getOrElse { RemoteSnapshot(emptySet(), null, null) }
        val merged = localRecords + remote.records
        writeFamily(code, merged, if (childName.isBlank()) remote.childName.orEmpty() else childName, if (dob.isBlank()) remote.dob.orEmpty() else dob)
        prefs.edit().putString("family_access_code", code).putStringSet("supabase_synced_records", merged).apply()
        RemoteSnapshot(merged, remote.childName, remote.dob)
    } }

    private fun readFamily(code: String): RemoteSnapshot {
        val response = JSONObject(functionCall(JSONObject().put("action", "restore").put("code", code)))
        val records = response.optJSONArray("records") ?: JSONArray()
        val entries = buildSet { for (i in 0 until records.length()) { val row = records.getJSONObject(i); add("${row.getString("dose_id")}|${row.getString("country")}") } }
        val profile = response.optJSONObject("profile")
        return RemoteSnapshot(entries, profile?.optString("child_name"), profile?.optString("date_of_birth"))
    }

    private fun writeFamily(code: String, records: Set<String>, name: String, dob: String) {
        val rows = JSONArray(); records.forEach { entry -> rows.put(JSONObject().put("dose_id", entry.substringBefore("|")).put("country", entry.substringAfter("|"))) }
        functionCall(JSONObject().put("action", "sync").put("code", code).put("records", rows).put("childName", name).put("dob", dob))
    }

    private fun functionCall(body: JSONObject): String = request("POST", "/functions/v1/vaxtrack-family-sync", apiKey, body.toString())

    suspend fun signIn(email: String, password: String): Result<Unit> = withContext(Dispatchers.IO) { runCatching {
        val body = JSONObject().put("email", email.trim()).put("password", password).toString()
        val response = JSONObject(request("POST", "/auth/v1/token?grant_type=password", apiKey, body))
        prefs.edit().putString("supabase_access_token", response.getString("access_token")).apply()
    } }

    suspend fun signUp(email: String, password: String): Result<Boolean> = withContext(Dispatchers.IO) { runCatching {
        val body = JSONObject().put("email", email.trim()).put("password", password).toString()
        val response = JSONObject(request("POST", "/auth/v1/signup", apiKey, body))
        response.optString("access_token").takeIf { it.isNotBlank() }?.let { prefs.edit().putString("supabase_access_token", it).apply(); true } ?: false
    } }

    private fun sessionToken(): String {
        val cached = prefs.getString("supabase_access_token", null)
        if (!cached.isNullOrBlank()) return cached
        val response = request("POST", "/auth/v1/signup", apiKey, JSONObject().put("data", JSONObject()).toString())
        val token = JSONObject(response).getString("access_token")
        prefs.edit().putString("supabase_access_token", token).apply()
        return token
    }

    private fun readRemote(token: String): RemoteSnapshot {
        val records = JSONArray(request("GET", "/rest/v1/vaccine_records?select=dose_id,country", token)).let { array ->
            buildSet { for (i in 0 until array.length()) { val row = array.getJSONObject(i); add("${row.getString("dose_id")}|${row.getString("country")}") } }
        }
        val profile = JSONArray(request("GET", "/rest/v1/child_profiles?select=child_name,date_of_birth&limit=1", token))
        return if (profile.length() == 0) RemoteSnapshot(records, null, null) else profile.getJSONObject(0).let { RemoteSnapshot(records, it.optString("child_name"), it.optString("date_of_birth")) }
    }

    private fun insertRecord(token: String, entry: String) {
        val doseId = entry.substringBefore("|"); val country = entry.substringAfter("|", "")
        if (country.isNotBlank()) request("POST", "/rest/v1/vaccine_records", token, JSONObject().put("dose_id", doseId).put("country", country).toString(), "Prefer" to "return=minimal")
    }

    private fun deleteRecord(token: String, entry: String) {
        val doseId = entry.substringBefore("|"); val country = entry.substringAfter("|", "")
        if (country.isNotBlank()) request("DELETE", "/rest/v1/vaccine_records?dose_id=eq.${URLencode(doseId)}&country=eq.${URLencode(country)}", token)
    }

    private fun upsertProfile(token: String, name: String, dob: String) = request("POST", "/rest/v1/child_profiles?on_conflict=user_id", token, JSONObject().put("child_name", name).put("date_of_birth", dob).toString(), "Prefer" to "resolution=merge-duplicates,return=minimal")

    private fun URLencode(value: String) = java.net.URLEncoder.encode(value, "UTF-8")
    private fun request(method: String, path: String, token: String, body: String? = null, vararg extra: Pair<String, String>): String {
        val connection = (URL(root + path).openConnection() as HttpURLConnection).apply {
            requestMethod = method; connectTimeout = 12_000; readTimeout = 12_000
            setRequestProperty("apikey", apiKey); setRequestProperty("Authorization", "Bearer $token")
            setRequestProperty("Content-Type", "application/json"); extra.forEach { setRequestProperty(it.first, it.second) }
            if (body != null) { doOutput = true; outputStream.bufferedWriter().use { it.write(body) } }
        }
        val code = connection.responseCode
        val text = (if (code in 200..299) connection.inputStream else connection.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
        if (code !in 200..299) error("Supabase request failed ($code): $text")
        return text
    }
}

private fun targetAgeMonths(dose: VaccineDose): Int = when {
    dose.timing.contains("birth", true) -> 0; dose.timing.contains("6 weeks") -> 1; dose.timing.contains("10 weeks") -> 2
    dose.timing.contains("14 weeks") -> 3; dose.timing.contains("2 months") -> 2; dose.timing.contains("4 months") -> 4
    dose.timing.contains("3 months") -> 3; dose.timing.contains("6 months") -> 6; dose.timing.contains("7 months") -> 7; dose.timing.contains("9") -> 9; dose.timing.contains("11") -> 11
    dose.timing.contains("12") -> 12; dose.timing.contains("15") -> 15; dose.timing.contains("16") -> 16; dose.timing.contains("18") -> 18; dose.timing.contains("24") -> 24
    dose.timing.contains("5–6") || dose.timing.contains("4–6") || dose.timing.contains("5 years") -> 60; dose.timing.contains("9–") -> 108
    dose.timing.contains("10 years") -> 120; dose.timing.contains("16 years") -> 192; else -> 0
}

private fun ageSortWeeks(dose: VaccineDose): Double {
    val timing = dose.timing.lowercase()
    if ("birth" in timing) return 0.0
    val number = Regex("\\d+(?:½)?").find(timing)?.value ?: return Double.POSITIVE_INFINITY
    val age = number.replace("½", "").toDouble() + if (number.endsWith("½")) .5 else 0.0
    return when {
        "week" in timing -> age
        "month" in timing -> age * 52.0 / 12.0
        "year" in timing -> age * 52.0
        else -> Double.POSITIVE_INFINITY
    }
}

@Composable private fun SortPicker(byAge: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Sort by", color = Color.Gray, fontSize = 13.sp)
        FilterChip(selected = byAge, onClick = { onChange(true) }, label = { Text("Age") })
        FilterChip(selected = !byAge, onClick = { onChange(false) }, label = { Text("A–Z") })
    }
}

private fun vaccineKey(dose: VaccineDose): String {
    val name = dose.vaccine.lowercase()
    val base = when {
        "bcg" in name -> "bcg"
        "rotavirus" in name -> "rotavirus"
        "mmr" in name -> "mmr"
        "varicella" in name -> "varicella"
        "influenza" in name -> "influenza"
        "hpv" in name -> "hpv"
        "typhoid" in name -> "typhoid"
        "menacwy" in name || "meningococcal" in name -> "meningococcal"
        "pneumococcal" in name || "pcv" in name -> "pneumococcal-pcv"
        "hepatitis-a" in name || "hepatitis a" in name || Regex("^hepa(?:[\\s-]|$)").containsMatchIn(name) -> "hepatitis-a"
        "hepatitis b" in name || "hepb" in name -> "hepatitis-b"
        "polio opv" in name || "opv" in name -> "polio-opv"
        "polio ipv" in name || "ipv" in name -> "polio-ipv"
        "hib" in name -> "hib"
        "dtap" in name || "dtwp" in name || "tdap" in name || name.startsWith("td") -> "diphtheria-tetanus-pertussis"
        else -> name.replace(Regex("\\s*-?\\s*dose\\s*\\d+"), "").trim()
    }
    val number = Regex("dose\\s*(\\d+)").find(name)?.groupValues?.get(1)
    return when {
        number != null -> "$base-dose-$number"
        base == "hepatitis-b" -> "$base-dose-1"
        else -> base
    }
}

private val schedules = mapOf(
    "India" to listOf(
        VaccineDose("in-bcg", "BCG", "Birth", "BCG"), VaccineDose("in-hepb0", "Hepatitis B", "Birth", "Hepatitis B"), VaccineDose("in-opv0", "OPV-0", "Birth", "Oral polio vaccine"),
        VaccineDose("in-dtp1", "DTwP/DTaP - Dose 1", "6 weeks", "Diphtheria, tetanus, pertussis"), VaccineDose("in-hib1", "Hib - Dose 1", "6 weeks", "Haemophilus influenzae type b"), VaccineDose("in-hepb1", "Hepatitis B - Dose 1", "6 weeks", "Hepatitis B"), VaccineDose("in-ipv1", "IPV - Dose 1", "6 weeks", "Inactivated polio vaccine"), VaccineDose("in-rota1", "Rotavirus - Dose 1", "6 weeks", "Rotavirus"), VaccineDose("in-pcv1", "PCV - Dose 1", "6 weeks", "Pneumococcal conjugate vaccine"),
        VaccineDose("in-dtp2", "DTwP/DTaP - Dose 2", "10 weeks", "Diphtheria, tetanus, pertussis"), VaccineDose("in-hib2", "Hib - Dose 2", "10 weeks", "Haemophilus influenzae type b"), VaccineDose("in-hepb2", "Hepatitis B - Dose 2", "10 weeks", "Hepatitis B"), VaccineDose("in-ipv2", "IPV - Dose 2", "10 weeks", "Inactivated polio vaccine"), VaccineDose("in-rota2", "Rotavirus - Dose 2", "10 weeks", "Rotavirus"), VaccineDose("in-pcv2", "PCV - Dose 2", "10 weeks", "Pneumococcal conjugate vaccine"),
        VaccineDose("in-dtp3", "DTwP/DTaP - Dose 3", "14 weeks", "Diphtheria, tetanus, pertussis"), VaccineDose("in-hib3", "Hib - Dose 3", "14 weeks", "Haemophilus influenzae type b"), VaccineDose("in-hepb3", "Hepatitis B - Dose 3", "14 weeks", "Hepatitis B"), VaccineDose("in-ipv3", "IPV - Dose 3", "14 weeks", "Inactivated polio vaccine"), VaccineDose("in-rota3", "Rotavirus - Dose 3", "14 weeks", "Rotavirus"), VaccineDose("in-pcv3", "PCV - Dose 3", "14 weeks", "Pneumococcal conjugate vaccine"),
        VaccineDose("in-tcv", "Typhoid conjugate vaccine (TCV)", "6 months", "Typhoid"), VaccineDose("in-flu1", "Influenza - Dose 1", "6 months", "Influenza"), VaccineDose("in-flu2", "Influenza - Dose 2", "7 months", "Influenza"), VaccineDose("in-mmr1", "MMR - Dose 1", "9 months", "Measles, mumps, rubella"), VaccineDose("in-hepa1", "Hepatitis-A - Dose 1", "12 months", "Hepatitis A"), VaccineDose("in-mmr2", "MMR - Dose 2", "15 months", "Measles, mumps, rubella"), VaccineDose("in-var1", "Varicella - Dose 1", "15 months", "Varicella"),
        VaccineDose("in-dtp4", "DTwP/DTaP - Dose 4", "16–18 months", "Diphtheria, tetanus, pertussis"), VaccineDose("in-hib4", "Hib - Dose 4", "16–18 months", "Haemophilus influenzae type b"), VaccineDose("in-ipv4", "IPV - Dose 4", "16–18 months", "Inactivated polio vaccine"), VaccineDose("in-pcv4", "PCV - Dose 4", "16–18 months", "Pneumococcal conjugate vaccine"), VaccineDose("in-var2", "Varicella - Dose 2", "16–18 months", "Varicella"), VaccineDose("in-hepa2", "Hepatitis-A - Dose 2", "16–18 months", "Hepatitis A"),
        VaccineDose("in-flu3", "Influenza - Dose 3", "2 years", "Influenza"), VaccineDose("in-flu4", "Influenza - Dose 4", "3 years", "Influenza"), VaccineDose("in-flu5", "Influenza - Dose 5", "4 years", "Influenza"), VaccineDose("in-mmr3", "MMR - Dose 3", "5 years", "Measles, mumps, rubella"), VaccineDose("in-dtp5", "DTwP/DTaP - Dose 5", "5 years", "Diphtheria, tetanus, pertussis"), VaccineDose("in-ipv5", "IPV - Dose 5", "5 years", "Inactivated polio vaccine"), VaccineDose("in-tdap", "Tdap/Td", "10 years", "Tetanus, diphtheria, pertussis"), VaccineDose("in-hpv1", "HPV - Dose 1", "10 years", "Human papillomavirus"), VaccineDose("in-hpv2", "HPV - Dose 2", "10½ years", "Human papillomavirus")
    ),
    "Germany" to listOf(
        VaccineDose("rota-1", "Rotavirus - Dose 1", "6 weeks", "Rotavirus"),
        VaccineDose("dtap-1", "DTaP - Dose 1", "2 months", "Diphtheria, tetanus, pertussis"), VaccineDose("hib-1", "Hib - Dose 1", "2 months", "Haemophilus influenzae type b"), VaccineDose("ipv-1", "Polio IPV - Dose 1", "2 months", "Polio"), VaccineDose("hepb-1", "Hepatitis B - Dose 1", "2 months", "Hepatitis B"), VaccineDose("pcv-1", "Pneumococcal PCV - Dose 1", "2 months", "Pneumococcal disease"),
        VaccineDose("rota-2", "Rotavirus - Dose 2", "3 months", "Rotavirus"),
        VaccineDose("rota-3", "Rotavirus - Dose 3", "4 months", "Rotavirus"), VaccineDose("dtap-2", "DTaP - Dose 2", "4 months", "Diphtheria, tetanus, pertussis"), VaccineDose("hib-2", "Hib - Dose 2", "4 months", "Haemophilus influenzae type b"), VaccineDose("ipv-2", "Polio IPV - Dose 2", "4 months", "Polio"), VaccineDose("hepb-2", "Hepatitis B - Dose 2", "4 months", "Hepatitis B"), VaccineDose("pcv-2", "Pneumococcal PCV - Dose 2", "4 months", "Pneumococcal disease"),
        VaccineDose("dtap-3", "DTaP - Dose 3", "11 months", "Diphtheria, tetanus, pertussis"), VaccineDose("hib-3", "Hib - Dose 3", "11 months", "Haemophilus influenzae type b"), VaccineDose("ipv-3", "Polio IPV - Dose 3", "11 months", "Polio"), VaccineDose("hepb-3", "Hepatitis B - Dose 3", "11 months", "Hepatitis B"), VaccineDose("pcv-3", "Pneumococcal PCV - Dose 3", "11 months", "Pneumococcal disease"), VaccineDose("men-c1", "Meningococcal C - Dose 1", "11–12 months", "Meningococcal disease"), VaccineDose("mmr-1", "MMR - Dose 1", "11 months", "Measles, mumps, rubella"), VaccineDose("var-1", "Varicella - Dose 1", "11 months", "Chickenpox"),
        VaccineDose("mmr-2", "MMR - Dose 2", "15 months", "Measles, mumps, rubella"), VaccineDose("var-2", "Varicella - Dose 2", "15 months", "Chickenpox"), VaccineDose("dtap-4", "DTaP - Dose 4", "5–6 years", "Diphtheria, tetanus, pertussis booster"), VaccineDose("dtap-5", "DTaP - Dose 5", "9–17 years", "Diphtheria, tetanus, pertussis booster"), VaccineDose("ipv-4", "Polio IPV - Dose 4", "9–17 years", "Polio booster"), VaccineDose("hpv-1", "HPV - Dose 1", "9–17 years", "Human papillomavirus"), VaccineDose("hpv-2", "HPV - Dose 2", "9–17 years", "Human papillomavirus")
    ),
    "USA" to listOf(
        VaccineDose("us-hepb", "Hepatitis B - Dose 1", "Birth", "Hepatitis B"), VaccineDose("us-rsv1", "Respiratory Syncytial Virus (RSV) - Dose 1", "Birth", "RSV"), VaccineDose("us-hepb2", "Hepatitis B - Dose 2", "1 month", "Hepatitis B"), VaccineDose("us-dtap1", "DTaP - Dose 1", "2 months", "Diphtheria, tetanus, pertussis"), VaccineDose("us-ipv1", "IPV - Dose 1", "2 months", "Polio"), VaccineDose("us-hib1", "Hib - Dose 1", "2 months", "Hib"), VaccineDose("us-pcv1", "PCV - Dose 1", "2 months", "Pneumococcal disease"), VaccineDose("us-rota1", "Rotavirus - Dose 1", "2 months", "Rotavirus"),
        VaccineDose("us-dtap2", "DTaP - Dose 2", "4 months", "Diphtheria, tetanus, pertussis"), VaccineDose("us-ipv2", "IPV - Dose 2", "4 months", "Polio"), VaccineDose("us-hib2", "Hib - Dose 2", "4 months", "Hib"), VaccineDose("us-pcv2", "PCV - Dose 2", "4 months", "Pneumococcal disease"), VaccineDose("us-rota2", "Rotavirus - Dose 2", "4 months", "Rotavirus"),
        VaccineDose("us-dtap3", "DTaP - Dose 3", "6 months", "Diphtheria, tetanus, pertussis"), VaccineDose("us-ipv3", "IPV - Dose 3", "6 months", "Polio"), VaccineDose("us-pcv3", "PCV - Dose 3", "6 months", "Pneumococcal disease"), VaccineDose("us-hepb3", "Hepatitis B - Dose 3", "6 months", "Hepatitis B"),
        VaccineDose("us-hepa1", "Hepatitis A - Dose 1", "12 months", "Hepatitis A"), VaccineDose("us-hepa2", "Hepatitis A - Dose 2", "12 months", "Hepatitis A"), VaccineDose("us-hib3", "Hib - Dose 3", "12 months", "Hib"), VaccineDose("us-pcv4", "PCV - Dose 4", "12 months", "Pneumococcal disease"), VaccineDose("us-mmr1", "MMR - Dose 1", "12 months", "Measles, mumps, rubella"), VaccineDose("us-var1", "Varicella - Dose 1", "12 months", "Chickenpox"), VaccineDose("us-dtap4", "DTaP - Dose 4", "15 months", "Diphtheria, tetanus, pertussis"),
        VaccineDose("us-dtap5", "DTaP - Dose 5", "4 years", "Diphtheria, tetanus, pertussis"), VaccineDose("us-ipv4", "IPV - Dose 4", "4 years", "Polio"), VaccineDose("us-mmr2", "MMR - Dose 2", "4 years", "Measles, mumps, rubella"), VaccineDose("us-var2", "Varicella - Dose 2", "4 years", "Chickenpox"), VaccineDose("us-hpv1", "HPV - Dose 1", "11 years", "Human papillomavirus"), VaccineDose("us-hpv2", "HPV - Dose 2", "11 years", "Human papillomavirus"), VaccineDose("us-menacwy", "Meningococcal - Dose 1", "11 years", "Meningococcal disease"), VaccineDose("us-tdap", "Tdap - Dose 1", "11 years", "Tetanus, diphtheria, pertussis"), VaccineDose("us-menacwy2", "Meningococcal - Dose 2", "16 years", "Meningococcal disease"), VaccineDose("us-flu", "Influenza", "Annual", "Influenza"), VaccineDose("us-covid", "COVID-19", "Annual", "COVID-19")
    )
)

class MainActivity : ComponentActivity() { override fun onCreate(savedInstanceState: Bundle?) { super.onCreate(savedInstanceState); setContent { VaxTrack() } } }

@Composable private fun VaxTrack() {
    val context = androidx.compose.ui.platform.LocalContext.current
    val prefs = remember { context.getSharedPreferences("vaxtrack", Context.MODE_PRIVATE) }
    var country by remember { mutableStateOf(prefs.getString("country", "India") ?: "India") }
    var recordEntries by remember { mutableStateOf(prefs.getStringSet("records", null) ?: emptySet()) }
    var childName by remember { mutableStateOf(prefs.getString("childName", "") ?: "") }
    var dob by remember { mutableStateOf(prefs.getString("dob", "") ?: "") }
    var familyConnected by remember { mutableStateOf(!prefs.getString("family_access_code", null).isNullOrBlank()) }
    var showProfile by remember { mutableStateOf(childName.isBlank() || dob.isBlank()) }
    var showAccount by remember { mutableStateOf(!showProfile && !familyConnected) }
    var showManage by remember { mutableStateOf(false) }
    var syncStatus by remember { mutableStateOf("Syncing securely…") }
    val syncScope = rememberCoroutineScope()
    val supabase = remember { SupabaseSync(prefs) }
    var tab by remember { mutableStateOf(0) }; var sheetOpen by remember { mutableStateOf(false) }
    val allDoses = schedules.values.flatten()
    val completed = recordEntries.map { it.substringBefore("|") }.toSet()
    val doses = schedules.getValue(country)
    val completedKeys = allDoses.filter { it.id in completed }.map(::vaccineKey).toSet()
    val visibleDoses = doses.filter { it.id in completed || vaccineKey(it) !in completedKeys }
    val done = doses.count { it.id in completed }
    val ageMonths = try { Period.between(LocalDate.parse(dob, DateTimeFormatter.ofPattern("dd/MM/yyyy")), LocalDate.now()).toTotalMonths().toInt() } catch (_: Exception) { 0 }
    fun syncNow(records: Set<String> = recordEntries, name: String = childName, birth: String = dob) { syncScope.launch {
        val snapshot = supabase.synchronize(records, name, birth)
        if (snapshot == null) syncStatus = "Saved on this phone · sync pending" else {
            recordEntries = snapshot.records; prefs.edit().putStringSet("records", snapshot.records).apply()
            if (childName.isBlank() && !snapshot.childName.isNullOrBlank() && !snapshot.dob.isNullOrBlank()) { childName = snapshot.childName; dob = snapshot.dob; prefs.edit().putString("childName", childName).putString("dob", dob).apply(); showProfile = false }
            syncStatus = "Synced privately"
        }
    } }
    LaunchedEffect(familyConnected) { if (familyConnected) syncNow() }
    fun record(dose: VaccineDose) { recordEntries = recordEntries + "${dose.id}|$country"; prefs.edit().putStringSet("records", recordEntries).apply(); syncNow() }
    fun removeRecord(dose: VaccineDose) { recordEntries = recordEntries.filterNot { it.substringBefore("|") == dose.id }.toSet(); prefs.edit().putStringSet("records", recordEntries).apply(); syncNow() }
    fun chooseCountry(value: String) { country = value; prefs.edit().putString("country", value).apply() }
    MaterialTheme(colorScheme = lightColorScheme(primary = Teal, background = Sand, surface = Color.White, onSurface = Ink)) {
        Scaffold(containerColor = Sand, bottomBar = { if (familyConnected) NavigationBar(containerColor = Color.White) { listOf("Overview", "Schedule", "Records").forEachIndexed { index, label -> NavigationBarItem(selected = tab == index, onClick = { tab = index }, icon = { Text(if (index == 0) "⌂" else if (index == 1) "◷" else "✓", fontSize = 19.sp) }, label = { Text(label) }) } } }) { padding ->
            Column(Modifier.fillMaxSize().padding(padding).padding(horizontal = 20.dp)) {
                if (!familyConnected) { Spacer(Modifier.weight(1f)); Text("VAXTRACK", color = Teal, fontSize = 14.sp, fontWeight = FontWeight.ExtraBold, letterSpacing = 2.sp); Spacer(Modifier.height(12.dp)); Text("Connect your family", color = Ink, fontSize = 28.sp, fontWeight = FontWeight.Bold); Spacer(Modifier.height(8.dp)); Text("Enter an 8-digit family code to securely unlock schedules and records.", color = Color.Gray); Spacer(Modifier.weight(1f)) } else {
                    Spacer(Modifier.height(20.dp)); Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) { Column(Modifier.weight(1f)) { Text("VAXTRACK", color = Teal, fontSize = 12.sp, fontWeight = FontWeight.ExtraBold, letterSpacing = 1.5.sp); Text(if (childName.isBlank()) "Vaccines, without the guesswork." else "$childName’s vaccine plan", color = Ink, fontSize = 26.sp, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis); Text(syncStatus, color = Color.Gray, fontSize = 11.sp) }; TextButton(onClick = { showManage = true }) { Text("Manage") } }; Spacer(Modifier.height(16.dp))
                    CountryPicker(country, ::chooseCountry); Spacer(Modifier.height(16.dp))
                    when (tab) { 0 -> Overview(visibleDoses, completed, done, ageMonths, childName, ::record, { sheetOpen = true }); 1 -> Schedule(doses, completed, completedKeys, ageMonths, ::record); else -> Records(allDoses, recordEntries, country, ::removeRecord) }
                }
            }
        }
        if (sheetOpen) RecordSheet(visibleDoses.filter { it.id !in completed }, { record(it); sheetOpen = false }, { sheetOpen = false })
        if (showProfile) ProfileDialog(childName, dob, { name, birth -> childName = name; dob = birth; prefs.edit().putString("childName", name).putString("dob", birth).apply(); showProfile = false; showAccount = true })
        if (showManage) ManageSheet(childName, dob, onDismiss = { showManage = false })
        if (showAccount) FamilyCodeDialog(supabase, recordEntries, childName, dob, required = !familyConnected, onRestored = { snapshot -> recordEntries = snapshot.records; prefs.edit().putStringSet("records", snapshot.records).apply(); if (childName.isBlank() && !snapshot.childName.isNullOrBlank()) { childName = snapshot.childName; dob = snapshot.dob.orEmpty(); prefs.edit().putString("childName", childName).putString("dob", dob).apply(); showProfile = false }; familyConnected = true; syncStatus = "Synced privately"; showAccount = false }, onDismiss = { showAccount = false })
    }
}

@Composable private fun CountryPicker(selected: String, onSelect: (String) -> Unit) { Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { schedules.keys.forEach { c -> FilterChip(selected = c == selected, onClick = { onSelect(c) }, label = { Text(c) }, colors = FilterChipDefaults.filterChipColors(selectedContainerColor = Mint, selectedLabelColor = Teal)) } } }
@Composable private fun Overview(doses: List<VaccineDose>, completed: Set<String>, done: Int, ageMonths: Int, childName: String, record: (VaccineDose) -> Unit, openSheet: () -> Unit) { val next = doses.firstOrNull { it.id !in completed && targetAgeMonths(it) >= ageMonths } ?: doses.firstOrNull { it.id !in completed }; LazyColumn(verticalArrangement = Arrangement.spacedBy(14.dp), contentPadding = PaddingValues(bottom = 16.dp)) { item { Card(colors = CardDefaults.cardColors(containerColor = Teal), shape = RoundedCornerShape(26.dp)) { Column(Modifier.padding(20.dp)) { Text("${if (childName.isBlank()) "Child" else childName}’s protection plan", color = Color.White.copy(alpha = .75f)); Text("$ageMonths months old", color = Color.White, fontSize = 25.sp, fontWeight = FontWeight.Bold); Spacer(Modifier.height(17.dp)); LinearProgressIndicator(progress = { if (doses.isEmpty()) 0f else done.toFloat() / doses.size.toFloat() }, modifier = Modifier.fillMaxWidth(), color = Color.White, trackColor = Color.White.copy(alpha = .22f)); Spacer(Modifier.height(8.dp)); Text("$done of ${doses.size} doses recorded", color = Color.White) } } }; item { Text("Next up", color = Ink, fontWeight = FontWeight.Bold, fontSize = 19.sp) }; item { if (next == null) AllCaughtUp() else NextDose(next, record) }; item { Button(onClick = openSheet, modifier = Modifier.fillMaxWidth().height(54.dp), shape = RoundedCornerShape(16.dp)) { Text("Record a vaccine") } }; item { Disclaimer() } } }
@Composable private fun NextDose(dose: VaccineDose, record: (VaccineDose) -> Unit) { Card(onClick = { record(dose) }, shape = RoundedCornerShape(20.dp), colors = CardDefaults.cardColors(containerColor = Color.White)) { Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) { Box(Modifier.size(46.dp).background(Mint, CircleShape), contentAlignment = Alignment.Center) { Text("+", color = Teal, fontSize = 24.sp) }; Spacer(Modifier.width(13.dp)); Column(Modifier.weight(1f)) { Text(dose.vaccine, fontWeight = FontWeight.Bold, color = Ink); Text(dose.protectsAgainst, color = Color.Gray, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis); Text(dose.timing, color = Teal, fontSize = 13.sp, fontWeight = FontWeight.SemiBold) }; Text("Record", color = Teal, fontSize = 12.sp, fontWeight = FontWeight.Bold) } } }
@Composable private fun AllCaughtUp() { Card(colors = CardDefaults.cardColors(containerColor = Mint), shape = RoundedCornerShape(20.dp)) { Text("All scheduled doses are recorded. Nice work!", Modifier.padding(18.dp), color = Ink) } }
@Composable private fun Schedule(doses: List<VaccineDose>, completed: Set<String>, completedKeys: Set<String>, ageMonths: Int, record: (VaccineDose) -> Unit) { var byAge by remember { mutableStateOf(true) }; val sorted = if (byAge) doses.sortedWith(compareBy({ ageSortWeeks(it) }, { it.vaccine.lowercase() })) else doses.sortedWith(compareBy({ it.vaccine.lowercase() }, { ageSortWeeks(it) })); LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(bottom = 16.dp)) { item { Text("Schedule", fontWeight = FontWeight.Bold, fontSize = 22.sp, color = Ink); Text("Doses recorded in another country stay visible here for reference.", color = Color.Gray, fontSize = 13.sp); SortPicker(byAge) { byAge = it } }; items(sorted) { d -> val isDone = d.id in completed; val elsewhere = !isDone && vaccineKey(d) in completedKeys; val missed = !isDone && !elsewhere && targetAgeMonths(d) < ageMonths; Card(onClick = { if (!isDone && !elsewhere) record(d) }, shape = RoundedCornerShape(18.dp)) { Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) { Text(if (isDone || elsewhere) "✓" else if (missed) "!" else "○", color = if (isDone || elsewhere) Teal else Amber, fontSize = 23.sp); Spacer(Modifier.width(12.dp)); Column(Modifier.weight(1f)) { Text(d.vaccine, fontWeight = FontWeight.Bold, color = Ink); Text(if (elsewhere) "Recorded in another country" else if (missed) "Missed - tap to record" else d.protectsAgainst, color = if (missed) Color(0xFF9A5C00) else Color.Gray, fontSize = 13.sp) }; Text(d.timing, color = Teal, fontSize = 12.sp) } } } } }
@Composable private fun ProfileDialog(initialName: String, initialDob: String, save: (String, String) -> Unit) { var name by remember { mutableStateOf(initialName) }; var birth by remember { mutableStateOf(TextFieldValue(initialDob, TextRange(initialDob.length))) }; Surface(color = Sand, modifier = Modifier.fillMaxSize()) { Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.Center) { Text("VAXTRACK", color = Teal, fontWeight = FontWeight.ExtraBold, letterSpacing = 2.sp); Spacer(Modifier.height(16.dp)); Card(shape = RoundedCornerShape(28.dp), colors = CardDefaults.cardColors(containerColor = Color.White)) { Column(Modifier.padding(24.dp)) { Box(Modifier.size(52.dp).background(Mint, CircleShape), contentAlignment = Alignment.Center) { Text("✦", color = Teal, fontSize = 24.sp) }; Spacer(Modifier.height(18.dp)); Text("Let’s set up your child’s plan", color = Ink, fontSize = 25.sp, fontWeight = FontWeight.Bold); Spacer(Modifier.height(7.dp)); Text("Their date of birth lets VaxTrack organise vaccines by age.", color = Color.Gray); Spacer(Modifier.height(22.dp)); OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("Child’s name") }, modifier = Modifier.fillMaxWidth(), singleLine = true); Spacer(Modifier.height(12.dp)); OutlinedTextField(value = birth, onValueChange = { incoming -> val formatted = formatDob(incoming.text); birth = TextFieldValue(formatted, TextRange(formatted.length)) }, label = { Text("Date of birth") }, placeholder = { Text("DD/MM/YYYY") }, modifier = Modifier.fillMaxWidth(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true); Spacer(Modifier.height(20.dp)); Button(onClick = { val value = birth.text; if (name.isNotBlank() && runCatching { LocalDate.parse(value, DateTimeFormatter.ofPattern("dd/MM/yyyy")) }.isSuccess) save(name, value) }, modifier = Modifier.fillMaxWidth().height(54.dp), shape = RoundedCornerShape(16.dp)) { Text("Continue") } } }; Spacer(Modifier.height(16.dp)); Text("You’ll connect a family code next to keep the plan safely synced.", color = Color.Gray, fontSize = 12.sp) } } }
@OptIn(ExperimentalMaterial3Api::class) @Composable private fun ManageSheet(childName: String, dob: String, onDismiss: () -> Unit) { ModalBottomSheet(onDismissRequest = onDismiss, containerColor = Color.White) { Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp).padding(bottom = 34.dp)) { Text("Family profile", color = Ink, fontSize = 23.sp, fontWeight = FontWeight.Bold); Spacer(Modifier.height(6.dp)); Text("Your information is safely connected and syncs automatically.", color = Color.Gray); Spacer(Modifier.height(20.dp)); Card(shape = RoundedCornerShape(20.dp), colors = CardDefaults.cardColors(containerColor = Mint), modifier = Modifier.fillMaxWidth()) { Row(Modifier.padding(17.dp), verticalAlignment = Alignment.CenterVertically) { Box(Modifier.size(40.dp).background(Teal, CircleShape), contentAlignment = Alignment.Center) { Text("✓", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold) }; Spacer(Modifier.width(13.dp)); Column { Text("Connected", color = Teal, fontWeight = FontWeight.Bold); Text("Family code and cloud sync are active", color = Ink, fontSize = 12.sp) } } }; Spacer(Modifier.height(20.dp)); Text("CHILD PROFILE", color = Color.Gray, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp); Spacer(Modifier.height(8.dp)); Card(shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth()) { Column(Modifier.padding(16.dp)) { Text(childName, color = Ink, fontWeight = FontWeight.Bold, fontSize = 18.sp); Text("Born $dob", color = Color.Gray, fontSize = 13.sp) } }; Spacer(Modifier.height(18.dp)); Text("Records added on this phone are automatically saved to your family profile.", color = Color.Gray, fontSize = 12.sp) } } }
@Composable private fun FamilyCodeDialog(sync: SupabaseSync, records: Set<String>, childName: String, dob: String, required: Boolean = false, onRestored: (RemoteSnapshot) -> Unit, onDismiss: () -> Unit) { var code by remember { mutableStateOf("") }; var message by remember { mutableStateOf("") }; var connecting by remember { mutableStateOf(false) }; val scope = rememberCoroutineScope(); Surface(color = Sand, modifier = Modifier.fillMaxSize()) { Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.Center) { Text("VAXTRACK", color = Teal, fontWeight = FontWeight.ExtraBold, letterSpacing = 2.sp); Spacer(Modifier.height(16.dp)); Card(shape = RoundedCornerShape(28.dp), colors = CardDefaults.cardColors(containerColor = Color.White)) { Column(Modifier.padding(24.dp)) { Box(Modifier.size(52.dp).background(Mint, CircleShape), contentAlignment = Alignment.Center) { Text("⌘", color = Teal, fontSize = 26.sp) }; Spacer(Modifier.height(18.dp)); Text(if (required) "Connect your family" else "Update family code", color = Ink, fontSize = 25.sp, fontWeight = FontWeight.Bold); Spacer(Modifier.height(7.dp)); Text(if (required) "Enter the shared 8-digit code to safely load your child’s records." else "Use the shared 8-digit code to restore or update this family’s cloud connection.", color = Color.Gray); Spacer(Modifier.height(22.dp)); OutlinedTextField(value = code, onValueChange = { code = it.filter(Char::isDigit).take(8) }, label = { Text("8-digit family code") }, placeholder = { Text("••••••••") }, modifier = Modifier.fillMaxWidth(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword), singleLine = true, enabled = !connecting); if (connecting) { Spacer(Modifier.height(14.dp)); Row(verticalAlignment = Alignment.CenterVertically) { CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp); Spacer(Modifier.width(8.dp)); Text("Connecting and loading your records…", color = Teal, fontSize = 12.sp) } }; if (message.isNotBlank()) { Spacer(Modifier.height(10.dp)); Text(message, color = Color(0xFFB3261E), fontSize = 12.sp) }; Spacer(Modifier.height(20.dp)); Button(enabled = code.length == 8 && !connecting, onClick = { connecting = true; message = ""; scope.launch { sync.connectFamily(code, records, childName, dob).onSuccess { snapshot -> connecting = false; onRestored(snapshot) }.onFailure { connecting = false; message = "Could not connect. Check the code and try again." } } }, modifier = Modifier.fillMaxWidth().height(54.dp), shape = RoundedCornerShape(16.dp)) { Text(if (connecting) "Connecting" else "Connect securely") }; if (!required) TextButton(enabled = !connecting, onClick = onDismiss, modifier = Modifier.fillMaxWidth()) { Text("Cancel") } } } } } }
@Composable private fun Records(doses: List<VaccineDose>, entries: Set<String>, country: String, remove: (VaccineDose) -> Unit) { var byAge by remember { mutableStateOf(true) }; val records = entries.filter { it.substringAfter("|", "") == country }.mapNotNull { entry -> doses.firstOrNull { it.id == entry.substringBefore("|") }?.let { it to entry.substringAfter("|", "Unknown") } }.let { if (byAge) it.sortedWith(compareBy({ row -> ageSortWeeks(row.first) }, { row -> row.first.vaccine.lowercase() })) else it.sortedWith(compareBy({ row -> row.first.vaccine.lowercase() }, { row -> ageSortWeeks(row.first) })) }; LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(bottom = 16.dp)) { item { Text("$country records", fontWeight = FontWeight.Bold, fontSize = 22.sp, color = Ink); Text("Only doses recorded in $country are shown here. Age is the scheduled age.", color = Color.Gray, fontSize = 13.sp); SortPicker(byAge) { byAge = it } }; if (records.isEmpty()) item { Card(shape = RoundedCornerShape(18.dp)) { Text("No vaccines have been recorded in $country yet.", Modifier.padding(18.dp), color = Ink) } } else items(records) { (d, administrationCountry) -> Card(shape = RoundedCornerShape(18.dp)) { Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) { Text("✓", color = Teal, fontSize = 22.sp); Spacer(Modifier.width(12.dp)); Column(Modifier.weight(1f)) { Text(d.vaccine, fontWeight = FontWeight.Bold, color = Ink); Text("Recorded · ${d.timing} · $administrationCountry", color = Color.Gray, fontSize = 13.sp) }; TextButton(onClick = { remove(d) }) { Text("Remove", color = Color(0xFFB3261E)) } } } } } }
@OptIn(ExperimentalMaterial3Api::class) @Composable private fun RecordSheet(remaining: List<VaccineDose>, record: (VaccineDose) -> Unit, dismiss: () -> Unit) { ModalBottomSheet(onDismissRequest = dismiss) { Column(Modifier.padding(horizontal = 22.dp).padding(bottom = 30.dp)) { Text("Record a vaccine", color = Ink, fontWeight = FontWeight.Bold, fontSize = 23.sp); Text("Select the dose given today.", color = Color.Gray); Spacer(Modifier.height(13.dp)); remaining.forEach { d -> OutlinedButton(onClick = { record(d) }, modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp), shape = RoundedCornerShape(14.dp)) { Column(Modifier.fillMaxWidth()) { Text(d.vaccine, fontWeight = FontWeight.SemiBold); Text(d.timing, color = Teal, fontSize = 12.sp) } } } } } }
@Composable private fun Disclaimer() { Card(colors = CardDefaults.cardColors(containerColor = Color(0xFFFFF3DD)), shape = RoundedCornerShape(16.dp)) { Text("Schedule information is a planning aid, not medical advice. Confirm doses, timing, eligibility, and catch-up plans with a clinician and the current national guidance.", Modifier.padding(14.dp), color = Ink, fontSize = 12.sp) } }
