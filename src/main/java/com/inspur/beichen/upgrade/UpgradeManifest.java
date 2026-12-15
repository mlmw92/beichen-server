package com.inspur.beichen.upgrade;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.ArrayList;
import java.util.List;

/** 升级包 manifest.json。 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class UpgradeManifest {

    public String version;
    @JsonProperty("previous_version_min")
    @JsonAlias("previousVersionMin")
    public String previousVersionMin;
    public String notes;
    public List<UpgradeComponent> components = new ArrayList<>();
}
