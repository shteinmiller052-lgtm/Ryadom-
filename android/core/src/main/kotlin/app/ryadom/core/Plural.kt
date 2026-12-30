package app.ryadom.core

/** Число со словом в нужной форме: «1 участник», «3 участника», «11 участников». */
fun counted(n: Int, one: String, few: String, many: String): String = "$n " + when {
    n % 10 == 1 && n % 100 != 11 -> one
    n % 10 in 2..4 && n % 100 !in 12..14 -> few
    else -> many
}
