  622  cd Honeywell
  625  more Honeywell_Partition.groovy 
  626  more Honeywell_Partition.groovy 
  628  more Honeywell_Partition.groovy 
  632  more Honeywell_Security.groovy 
  634  more Honeywell_Partition.groovy 
  637  ../../hpm manifest-create packageManifest.json --name "Honeywell Security" --author "Brian Wilson" --comunitylink=https://community.hubitat.com/t/release-envisalink-app-driver-for-vista-ademco-honeywell-alarm-via-smartthings-nodeproxy/9726 --documentationLink=https://github.com/bdwilson/hubitat/tree/master/Honeywell --version 1.0.1
  638  ../../hpm manifest-create packageManifest.json --name "Honeywell Security" --author "Brian Wilson" --communitylink=https://community.hubitat.com/t/release-envisalink-app-driver-for-vista-ademco-honeywell-alarm-via-smartthings-nodeproxy/9726 --documentationLink=https://github.com/bdwilson/hubitat/tree/master/Honeywell --version 1.0.1
  649  cd Honeywell
  653  ../../hpm manifest-add-driver --location=https://raw.githubusercontent.com/bdwilson/hubitat/master/Honeywell/Honeywell_Zone_Contact.groovy --required=true --version=1.0.1 packageManifest.json 
  654  ../../hpm manifest-add-driver --location=https://raw.githubusercontent.com/bdwilson/hubitat/master/Honeywell/Honeywell_Zone_Motion.groovy --required=true --version=1.0.1 packageManifest.json 
  655  ../../hpm manifest-add-driver --location=https://raw.githubusercontent.com/bdwilson/hubitat/master/Honeywell/Honeywell_Zone_Smoke.groovy --required=true --version=1.0.1 packageManifest.json 
  656  ../../hpm manifest-add-driver --location=https://raw.githubusercontent.com/bdwilson/hubitat/master/Honeywell/Honeywell_Partition.groovy --required=true --version=1.0.1 packageManifest.json 
  657  ../../hpm manifest-add-app --location=https://raw.githubusercontent.com/bdwilson/hubitat/master/Honeywell/Honeywell_Security.groovy --required=true --version=1.0.1 packageManifest.json 
  658  history | grep Honey
  659  history | grep Honey > hpm.sh
