  597  cd NeoSmart/
  600  more NeoSmart.groovy 
  601  ../../hpm manifest-create packageManifest.json --name "Neosmart Blinds" --author "Brian Wilson" --documentationLink https://github.com/bdwilson/hubitat/tree/master/NeoSmart --communitylink https://community.hubitat.com/t/neo-smart-controller-for-blinds/26391 --version 1.3.2
  603  ../../hpm manifest-add-driver --location=https://raw.githubusercontent.com/bdwilson/hubitat/master/NeoSmart/NeoSmart.groovy --version=1.3.2 packageManifest.json 
  643  cd NeoSmart/
  662  cd NeoSmart/
  663  history | grep Neo > hpm.sh
