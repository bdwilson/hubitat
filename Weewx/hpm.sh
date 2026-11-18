  208  cd Weewx/
  210  vi Weewx_Local_Capabilities-Hubitat.groovy 
  562  cd Weewx/
  565  more Weewx_Local_Capabilities-Hubitat.groovy 
  567  cp Weewx_Local_Capabilities-Hubitat.groovy 
  568  vi Weewx_Local_Capabilities-Hubitat.groovy 
  576  ../../hpm manifest-create packageManifest.json --name "Weewx Local Capabilities" --author "Brian Wilson" --communitylink https://community.hubitat.com/t/release-weewx-local-capabilities/17709 --version 1.0.0
  580  ../../hpm manifest-add-driver --location=https://raw.githubusercontent.com/bdwilson/hubitat/master/Weewx/Weewx_Local_Capabilities-Hubitat.groovy --version=1.0.0 packageManifest.json 
  669  cd Weewx/
  671  history | grep Wee > hpm.sh
