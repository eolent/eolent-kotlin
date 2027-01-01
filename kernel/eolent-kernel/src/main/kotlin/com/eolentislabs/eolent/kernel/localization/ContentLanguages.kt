package com.eolentislabs.eolent.kernel.localization

/**
 * The languages in which a tenant keeps the texts of records (hub `spec/content-languages.md`): the setting
 * `Localization.ContentLanguages`, a comma-separated list of BCP 47 tags, the main one first. The plain property of a
 * record holds the main language; only the others are stored as translations.
 */
public object ContentLanguages {
    public const val SETTING: String = "Localization.ContentLanguages"
    public const val MAX_LANGUAGES: Int = 20

    /**
     * The tags of [value] in its order, spaces around a tag ignored; an empty list for an empty value, and null when a tag
     * is not well formed, one is there twice (compared without case) or there are more than [MAX_LANGUAGES].
     */
    public fun parse(value: String): List<String>? {
        if (value.isBlank()) return emptyList()
        val tags = value.split(',').map(String::trim)
        val valid =
            tags.size <= MAX_LANGUAGES && tags.all(Cultures::isValidTag) && tags.distinctBy(String::lowercase).size == tags.size
        return tags.takeIf { valid }
    }
}
